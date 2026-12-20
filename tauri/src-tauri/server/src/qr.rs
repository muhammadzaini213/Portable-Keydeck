//! Pairing QR code: PNG for the pairing page, SVG for the receiver window,
//! and coloured blocks for a terminal.

use qrcode::{Color, QrCode};

/// Module matrix with a 4-module quiet zone, `true` = dark.
pub fn matrix(text: &str) -> Option<Vec<Vec<bool>>> {
    let code = QrCode::new(text.as_bytes()).ok()?;
    let width = code.width();
    let colors = code.to_colors();
    let border = 4;
    let size = width + 2 * border;
    let mut rows = vec![vec![false; size]; size];
    for y in 0..width {
        for x in 0..width {
            rows[y + border][x + border] = colors[y * width + x] == Color::Dark;
        }
    }
    Some(rows)
}

pub fn svg(text: &str) -> Option<String> {
    let code = QrCode::new(text.as_bytes()).ok()?;
    Some(
        code.render::<qrcode::render::svg::Color>()
            .min_dimensions(256, 256)
            .quiet_zone(true)
            .build(),
    )
}

/// Terminal rendering (two spaces per module, ANSI background colours).
pub fn terminal(text: &str) -> Option<String> {
    let rows = matrix(text)?;
    let lines: Vec<String> = rows
        .iter()
        .map(|row| {
            let mut line: String = row
                .iter()
                .map(|&dark| if dark { "\x1b[40m  " } else { "\x1b[47m  " })
                .collect();
            line.push_str("\x1b[0m");
            line
        })
        .collect();
    Some(lines.join("\n"))
}

/// 1-bit greyscale PNG, 8 pixels per module.
pub fn png(text: &str) -> Option<Vec<u8>> {
    const SCALE: usize = 8;
    let rows = matrix(text)?;
    let side = rows.len() * SCALE;
    let row_bytes = side.div_ceil(8);
    let mut raw = Vec::with_capacity((row_bytes + 1) * side);
    for row in &rows {
        let mut line = vec![0u8; row_bytes];
        for (x, &dark) in row.iter().enumerate() {
            if !dark {
                for px in x * SCALE..(x + 1) * SCALE {
                    line[px / 8] |= 0x80 >> (px % 8);
                }
            }
        }
        for _ in 0..SCALE {
            raw.push(0); // filter: none
            raw.extend_from_slice(&line);
        }
    }
    let mut out = b"\x89PNG\r\n\x1a\n".to_vec();
    let mut ihdr = Vec::new();
    ihdr.extend_from_slice(&(side as u32).to_be_bytes());
    ihdr.extend_from_slice(&(side as u32).to_be_bytes());
    ihdr.extend_from_slice(&[1, 0, 0, 0, 0]); // depth 1, greyscale
    chunk(&mut out, b"IHDR", &ihdr);
    chunk(&mut out, b"IDAT", &zlib_stored(&raw));
    chunk(&mut out, b"IEND", &[]);
    Some(out)
}

fn chunk(out: &mut Vec<u8>, kind: &[u8; 4], data: &[u8]) {
    out.extend_from_slice(&(data.len() as u32).to_be_bytes());
    let start = out.len();
    out.extend_from_slice(kind);
    out.extend_from_slice(data);
    let crc = crc32(&out[start..]);
    out.extend_from_slice(&crc.to_be_bytes());
}

/// zlib stream made of uncompressed deflate blocks.
fn zlib_stored(data: &[u8]) -> Vec<u8> {
    let mut out = vec![0x78, 0x01];
    let mut blocks = data.chunks(65535).peekable();
    if blocks.peek().is_none() {
        out.extend_from_slice(&[1, 0, 0, 0xFF, 0xFF]);
    }
    while let Some(block) = blocks.next() {
        out.push(if blocks.peek().is_none() { 1 } else { 0 });
        let len = block.len() as u16;
        out.extend_from_slice(&len.to_le_bytes());
        out.extend_from_slice(&(!len).to_le_bytes());
        out.extend_from_slice(block);
    }
    let (mut a, mut b) = (1u32, 0u32);
    for &byte in data {
        a = (a + byte as u32) % 65521;
        b = (b + a) % 65521;
    }
    out.extend_from_slice(&((b << 16) | a).to_be_bytes());
    out
}

fn crc32(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &byte in data {
        crc ^= byte as u32;
        for _ in 0..8 {
            crc = if crc & 1 != 0 {
                (crc >> 1) ^ 0xEDB8_8320
            } else {
                crc >> 1
            };
        }
    }
    !crc
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crc_matches_reference() {
        assert_eq!(crc32(b"IEND"), 0xAE42_6082);
    }

    #[test]
    fn png_has_signature_and_end() {
        let png = png("http://192.168.1.2:8090/").unwrap();
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));
        assert!(png.ends_with(&[0xAE, 0x42, 0x60, 0x82]));
    }
}
