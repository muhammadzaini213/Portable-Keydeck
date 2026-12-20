//! Native screen capture, used when ffmpeg is missing or cannot capture.
//!
//! * Linux: X11 `XGetImage` on the root window (libX11 loaded at run time)
//! * Windows: GDI `BitBlt` from the desktop DC
//! * macOS: `CGDisplayCreateImage` (needs Screen Recording permission)
//!
//! Frames are scaled to the stream width and encoded as JPEG here.

/// A captured screen in BGRA (4 bytes per pixel, `stride` bytes per row).
pub struct Frame {
    pub width: usize,
    pub height: usize,
    pub stride: usize,
    pub bgra: Vec<u8>,
}

pub trait Grabber {
    fn grab(&mut self) -> Result<Frame, String>;
}

/// Open the native grabber for this OS (`display` is the X11 display name).
pub fn open(display: Option<&str>) -> Result<Box<dyn Grabber>, String> {
    #[cfg(target_os = "linux")]
    {
        x11::X11Grabber::open(display).map(|g| Box::new(g) as Box<dyn Grabber>)
    }
    #[cfg(windows)]
    {
        let _ = display;
        Ok(Box::new(gdi::GdiGrabber))
    }
    #[cfg(target_os = "macos")]
    {
        let _ = display;
        Ok(Box::new(cg::CgGrabber))
    }
    #[cfg(not(any(target_os = "linux", windows, target_os = "macos")))]
    {
        let _ = display;
        Err("no native screen capture on this system".into())
    }
}

/// Screen size from the OS, when it can tell without a capture.
pub fn screen_size() -> Option<(u32, u32)> {
    #[cfg(windows)]
    {
        return gdi::screen_size();
    }
    #[cfg(target_os = "macos")]
    {
        let (w, h) = crate::input::macos_display_size();
        return (w > 0 && h > 0).then_some((w as u32, h as u32));
    }
    #[allow(unreachable_code)]
    None
}

/// Scale to `out_w` wide (box filter) and encode as JPEG.
/// Returns (width, height, jpeg bytes).
pub fn encode(frame: &Frame, out_w: usize, quality: u8) -> Result<(usize, usize, Vec<u8>), String> {
    if frame.width == 0 || frame.height == 0 {
        return Err("empty frame".into());
    }
    let out_w = out_w.min(frame.width).max(1);
    let out_h = ((frame.height as f64 * out_w as f64 / frame.width as f64).round() as usize).max(1);
    let mut rgb = vec![0u8; out_w * out_h * 3];
    let xs: Vec<(usize, usize)> = (0..out_w)
        .map(|x| {
            let a = x * frame.width / out_w;
            let b = ((x + 1) * frame.width / out_w).max(a + 1).min(frame.width);
            (a, b)
        })
        .collect();
    for y in 0..out_h {
        let y0 = y * frame.height / out_h;
        let y1 = ((y + 1) * frame.height / out_h)
            .max(y0 + 1)
            .min(frame.height);
        for (x, &(x0, x1)) in xs.iter().enumerate() {
            let (mut r, mut g, mut b) = (0u32, 0u32, 0u32);
            for sy in y0..y1 {
                let row = &frame.bgra[sy * frame.stride..];
                for sx in x0..x1 {
                    let p = &row[sx * 4..sx * 4 + 4];
                    b += p[0] as u32;
                    g += p[1] as u32;
                    r += p[2] as u32;
                }
            }
            let n = ((y1 - y0) * (x1 - x0)) as u32;
            let o = (y * out_w + x) * 3;
            rgb[o] = (r / n) as u8;
            rgb[o + 1] = (g / n) as u8;
            rgb[o + 2] = (b / n) as u8;
        }
    }
    let mut jpeg = Vec::new();
    jpeg_encoder::Encoder::new(&mut jpeg, quality)
        .encode(
            &rgb,
            out_w as u16,
            out_h as u16,
            jpeg_encoder::ColorType::Rgb,
        )
        .map_err(|e| e.to_string())?;
    Ok((out_w, out_h, jpeg))
}

#[cfg(target_os = "linux")]
mod x11 {
    use std::ffi::{c_char, c_int, c_uint, c_ulong, c_void, CString};

    use super::{Frame, Grabber};

    #[repr(C)]
    struct XImage {
        width: c_int,
        height: c_int,
        xoffset: c_int,
        format: c_int,
        data: *mut c_char,
        byte_order: c_int,
        bitmap_unit: c_int,
        bitmap_bit_order: c_int,
        bitmap_pad: c_int,
        depth: c_int,
        bytes_per_line: c_int,
        bits_per_pixel: c_int,
        red_mask: c_ulong,
        green_mask: c_ulong,
        blue_mask: c_ulong,
        obdata: *mut c_char,
        create_image: *const c_void,
        destroy_image: Option<unsafe extern "C" fn(*mut XImage) -> c_int>,
    }

    type OpenDisplay = unsafe extern "C" fn(*const c_char) -> *mut c_void;
    type CloseDisplay = unsafe extern "C" fn(*mut c_void) -> c_int;
    type DefaultRoot = unsafe extern "C" fn(*mut c_void) -> c_ulong;
    type DefaultScreen = unsafe extern "C" fn(*mut c_void) -> c_int;
    type DisplaySize = unsafe extern "C" fn(*mut c_void, c_int) -> c_int;
    type GetImage = unsafe extern "C" fn(
        *mut c_void,
        c_ulong,
        c_int,
        c_int,
        c_uint,
        c_uint,
        c_ulong,
        c_int,
    ) -> *mut XImage;

    const Z_PIXMAP: c_int = 2;

    pub struct X11Grabber {
        lib: *mut c_void,
        display: *mut c_void,
        close: CloseDisplay,
        root: c_ulong,
        screen: c_int,
        width: DisplaySize,
        height: DisplaySize,
        get_image: GetImage,
    }

    unsafe fn sym<T>(lib: *mut c_void, name: &str) -> Result<T, String> {
        let cname = CString::new(name).unwrap();
        let ptr = libc::dlsym(lib, cname.as_ptr());
        if ptr.is_null() {
            return Err(format!("libX11 has no {name}"));
        }
        Ok(std::mem::transmute_copy(&ptr))
    }

    impl X11Grabber {
        pub fn open(display: Option<&str>) -> Result<X11Grabber, String> {
            unsafe {
                let mut lib = std::ptr::null_mut();
                for name in ["libX11.so.6", "libX11.so"] {
                    let cname = CString::new(name).unwrap();
                    lib = libc::dlopen(cname.as_ptr(), libc::RTLD_NOW | libc::RTLD_LOCAL);
                    if !lib.is_null() {
                        break;
                    }
                }
                if lib.is_null() {
                    return Err("libX11 not found".into());
                }
                let open: OpenDisplay = sym(lib, "XOpenDisplay")?;
                let name = display.map(|d| CString::new(d).unwrap_or_default());
                let handle = open(name.as_ref().map_or(std::ptr::null(), |n| n.as_ptr()));
                if handle.is_null() {
                    libc::dlclose(lib);
                    return Err("cannot open the X11 display".into());
                }
                let root: DefaultRoot = sym(lib, "XDefaultRootWindow")?;
                let screen: DefaultScreen = sym(lib, "XDefaultScreen")?;
                Ok(X11Grabber {
                    lib,
                    display: handle,
                    close: sym(lib, "XCloseDisplay")?,
                    root: root(handle),
                    screen: screen(handle),
                    width: sym(lib, "XDisplayWidth")?,
                    height: sym(lib, "XDisplayHeight")?,
                    get_image: sym(lib, "XGetImage")?,
                })
            }
        }

        pub fn size(&self) -> (u32, u32) {
            unsafe {
                (
                    (self.width)(self.display, self.screen) as u32,
                    (self.height)(self.display, self.screen) as u32,
                )
            }
        }
    }

    impl Grabber for X11Grabber {
        fn grab(&mut self) -> Result<Frame, String> {
            let (w, h) = self.size();
            unsafe {
                let image = (self.get_image)(self.display, self.root, 0, 0, w, h, !0, Z_PIXMAP);
                if image.is_null() {
                    return Err("XGetImage failed".into());
                }
                let img = &*image;
                let result = if img.bits_per_pixel != 32 || img.data.is_null() {
                    Err(format!(
                        "unsupported X11 pixel format ({} bpp)",
                        img.bits_per_pixel
                    ))
                } else {
                    let stride = img.bytes_per_line as usize;
                    let len = stride * img.height as usize;
                    let bgra = std::slice::from_raw_parts(img.data as *const u8, len).to_vec();
                    Ok(Frame {
                        width: img.width as usize,
                        height: img.height as usize,
                        stride,
                        bgra,
                    })
                };
                if let Some(destroy) = img.destroy_image {
                    destroy(image);
                }
                result
            }
        }
    }

    impl Drop for X11Grabber {
        fn drop(&mut self) {
            unsafe {
                (self.close)(self.display);
                libc::dlclose(self.lib);
            }
        }
    }

    /// Root window size of `display`, if it can be opened.
    pub fn display_size(display: Option<&str>) -> Option<(u32, u32)> {
        X11Grabber::open(display).ok().map(|g| g.size())
    }
}

#[cfg(target_os = "linux")]
pub use x11::display_size as x11_display_size;

#[cfg(windows)]
mod gdi {
    use windows_sys::Win32::Graphics::Gdi::*;
    use windows_sys::Win32::UI::WindowsAndMessaging::{GetSystemMetrics, SM_CXSCREEN, SM_CYSCREEN};

    use super::{Frame, Grabber};

    pub fn screen_size() -> Option<(u32, u32)> {
        let (w, h) = unsafe { (GetSystemMetrics(SM_CXSCREEN), GetSystemMetrics(SM_CYSCREEN)) };
        (w > 0 && h > 0).then_some((w as u32, h as u32))
    }

    pub struct GdiGrabber;

    impl Grabber for GdiGrabber {
        fn grab(&mut self) -> Result<Frame, String> {
            let (w, h) = screen_size().ok_or("cannot read the screen size")?;
            let (w, h) = (w as i32, h as i32);
            unsafe {
                let screen = GetDC(std::ptr::null_mut());
                if screen.is_null() {
                    return Err("GetDC failed".into());
                }
                let mem = CreateCompatibleDC(screen);
                let mut info: BITMAPINFO = std::mem::zeroed();
                info.bmiHeader.biSize = std::mem::size_of::<BITMAPINFOHEADER>() as u32;
                info.bmiHeader.biWidth = w;
                info.bmiHeader.biHeight = -h; // top-down rows
                info.bmiHeader.biPlanes = 1;
                info.bmiHeader.biBitCount = 32;
                info.bmiHeader.biCompression = BI_RGB;
                let mut bits = std::ptr::null_mut();
                let bitmap = CreateDIBSection(
                    mem,
                    &info,
                    DIB_RGB_COLORS,
                    &mut bits,
                    std::ptr::null_mut(),
                    0,
                );
                let result = if bitmap.is_null() || bits.is_null() {
                    Err("CreateDIBSection failed".to_string())
                } else {
                    let old = SelectObject(mem, bitmap);
                    let ok = BitBlt(mem, 0, 0, w, h, screen, 0, 0, SRCCOPY | CAPTUREBLT);
                    let frame = if ok != 0 {
                        let len = (w * h * 4) as usize;
                        let bgra = std::slice::from_raw_parts(bits as *const u8, len).to_vec();
                        Ok(Frame {
                            width: w as usize,
                            height: h as usize,
                            stride: w as usize * 4,
                            bgra,
                        })
                    } else {
                        Err("BitBlt failed".to_string())
                    };
                    SelectObject(mem, old);
                    DeleteObject(bitmap);
                    frame
                };
                DeleteDC(mem);
                ReleaseDC(std::ptr::null_mut(), screen);
                result
            }
        }
    }
}

#[cfg(target_os = "macos")]
mod cg {
    use std::ffi::c_void;

    use super::{Frame, Grabber};

    #[link(name = "CoreGraphics", kind = "framework")]
    extern "C" {
        fn CGMainDisplayID() -> u32;
        fn CGDisplayCreateImage(display: u32) -> *mut c_void;
        fn CGImageGetWidth(image: *mut c_void) -> usize;
        fn CGImageGetHeight(image: *mut c_void) -> usize;
        fn CGImageGetBytesPerRow(image: *mut c_void) -> usize;
        fn CGImageGetBitsPerPixel(image: *mut c_void) -> usize;
        fn CGImageGetDataProvider(image: *mut c_void) -> *mut c_void;
        fn CGDataProviderCopyData(provider: *mut c_void) -> *const c_void;
    }

    #[link(name = "CoreFoundation", kind = "framework")]
    extern "C" {
        fn CFDataGetBytePtr(data: *const c_void) -> *const u8;
        fn CFDataGetLength(data: *const c_void) -> isize;
        fn CFRelease(object: *const c_void);
    }

    pub struct CgGrabber;

    impl Grabber for CgGrabber {
        fn grab(&mut self) -> Result<Frame, String> {
            unsafe {
                let image = CGDisplayCreateImage(CGMainDisplayID());
                if image.is_null() {
                    return Err("CGDisplayCreateImage failed (allow Screen Recording)".into());
                }
                let width = CGImageGetWidth(image);
                let height = CGImageGetHeight(image);
                let stride = CGImageGetBytesPerRow(image);
                let result = if CGImageGetBitsPerPixel(image) != 32 {
                    Err("unsupported pixel format".to_string())
                } else {
                    let data = CGDataProviderCopyData(CGImageGetDataProvider(image));
                    if data.is_null() {
                        Err("no image data".to_string())
                    } else {
                        let len = CFDataGetLength(data) as usize;
                        let bgra = std::slice::from_raw_parts(CFDataGetBytePtr(data), len).to_vec();
                        CFRelease(data);
                        if len < stride * height {
                            Err("short image data".to_string())
                        } else {
                            Ok(Frame {
                                width,
                                height,
                                stride,
                                bgra,
                            })
                        }
                    }
                };
                CFRelease(image);
                result
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encode_scales_and_makes_jpeg() {
        let (w, h) = (1920, 1080);
        let frame = Frame {
            width: w,
            height: h,
            stride: w * 4,
            bgra: vec![128; w * h * 4],
        };
        let (ow, oh, jpeg) = encode(&frame, 800, 65).unwrap();
        assert_eq!((ow, oh), (800, 450));
        assert_eq!(&jpeg[..2], &[0xFF, 0xD8]);
        assert_eq!(crate::stream::jpeg_size(&jpeg), (800, 450));
    }
}
