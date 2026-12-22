//! PC audio capture on Windows (WASAPI loopback) and macOS (CoreAudio process
//! tap, macOS 14.6 or newer), converted to the stream format of `audio.rs`.

use crate::audio::RATE;

/// Mixes interleaved frames to mono and resamples to 16 kHz PCM16 by
/// averaging the input under each output sample.
struct Downsampler {
    channels: usize,
    /// Input frames per output sample.
    step: f64,
    remaining: f64,
    sum: f64,
}

impl Downsampler {
    fn new(channels: usize, rate: u32) -> Downsampler {
        let step = rate.max(1) as f64 / RATE as f64;
        Downsampler {
            channels: channels.max(1),
            step,
            remaining: step,
            sum: 0.0,
        }
    }

    fn push(&mut self, samples: &[f32], out: &mut Vec<u8>) {
        for frame in samples.chunks_exact(self.channels) {
            let value = frame.iter().map(|&s| s as f64).sum::<f64>() / self.channels as f64;
            let mut width = 1.0;
            while width >= self.remaining {
                self.sum += value * self.remaining;
                let sample = (self.sum / self.step * 32767.0).round();
                out.extend_from_slice(&(sample.clamp(-32768.0, 32767.0) as i16).to_le_bytes());
                width -= self.remaining;
                self.sum = 0.0;
                self.remaining = self.step;
            }
            self.sum += value * width;
            self.remaining -= width;
        }
    }
}

#[cfg(any(windows, target_os = "macos"))]
pub use native::{capture_loop, name, unavailable};

#[cfg(any(windows, target_os = "macos"))]
mod native {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::mpsc::{sync_channel, Receiver, RecvTimeoutError};
    use std::sync::Arc;
    use std::time::{Duration, Instant};

    use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
    use cpal::{ErrorKind, FromSample, SampleFormat, SizedSample};

    use super::Downsampler;
    use crate::audio::{payload, CHUNK};
    use crate::hub::Hub;
    use crate::Logger;

    pub fn name() -> &'static str {
        if cfg!(windows) {
            "WASAPI loopback"
        } else {
            "CoreAudio tap"
        }
    }

    /// Why this system cannot capture its own output, if it cannot.
    #[cfg(windows)]
    pub fn unavailable() -> Option<&'static str> {
        None
    }

    /// CoreAudio is weakly linked (see `src-tauri/build.rs`): the process tap
    /// functions do not exist on older systems and must not be called there.
    #[cfg(target_os = "macos")]
    pub fn unavailable() -> Option<&'static str> {
        let mut buffer = [0u8; 32];
        let mut size = buffer.len();
        let status = unsafe {
            libc::sysctlbyname(
                c"kern.osproductversion".as_ptr(),
                buffer.as_mut_ptr().cast(),
                &mut size,
                std::ptr::null_mut(),
                0,
            )
        };
        let text = String::from_utf8_lossy(&buffer);
        let mut parts = text
            .trim_end_matches('\0')
            .split('.')
            .map(|part| part.parse::<u32>().unwrap_or(0));
        let version = (parts.next().unwrap_or(0), parts.next().unwrap_or(0));
        (status != 0 || version < (14, 6)).then_some("needs macOS 14.6 or newer")
    }

    /// An open capture of the default output; dropping it stops the capture.
    struct Capture {
        _stream: cpal::Stream,
        samples: Receiver<Vec<f32>>,
        failed: Arc<AtomicBool>,
        device_id: Option<cpal::DeviceId>,
        downsampler: Downsampler,
    }

    fn default_id() -> Option<cpal::DeviceId> {
        cpal::default_host().default_output_device()?.id().ok()
    }

    fn open_as<T>(
        device: &cpal::Device,
        config: cpal::StreamConfig,
        log: &Logger,
    ) -> Result<Capture, String>
    where
        T: SizedSample + Send + 'static,
        f32: FromSample<T>,
    {
        let (tx, samples) = sync_channel::<Vec<f32>>(64);
        let failed = Arc::new(AtomicBool::new(false));
        let on_error = {
            let (failed, log) = (failed.clone(), log.clone());
            move |error: cpal::Error| {
                // These leave the stream running.
                if matches!(
                    error.kind(),
                    ErrorKind::DeviceChanged | ErrorKind::Xrun | ErrorKind::RealtimeDenied
                ) {
                    return;
                }
                if !failed.swap(true, Ordering::SeqCst) {
                    log(&format!("[audio] capture stopped: {error}"));
                }
            }
        };
        let downsampler = Downsampler::new(config.channels as usize, config.sample_rate);
        // An output device opened for input records what it plays.
        let stream = device
            .build_input_stream::<T, _, _>(
                config,
                move |data: &[T], _: &cpal::InputCallbackInfo| {
                    let block = data.iter().map(|&s| f32::from_sample_(s)).collect();
                    let _ = tx.try_send(block);
                },
                on_error,
                Some(Duration::from_secs(5)),
            )
            .map_err(|error| error.to_string())?;
        stream.play().map_err(|error| error.to_string())?;
        Ok(Capture {
            _stream: stream,
            samples,
            failed,
            device_id: device.id().ok(),
            downsampler,
        })
    }

    fn open(log: &Logger) -> Result<Capture, String> {
        let device = cpal::default_host()
            .default_output_device()
            .ok_or("no audio output")?;
        // cpal records the inputs of a device that has any (a USB audio
        // interface on macOS): never stream a microphone by mistake.
        if device.supports_input() {
            return Err("the output device also has inputs; pick another output".into());
        }
        let config = device
            .default_output_config()
            .map_err(|error| error.to_string())?;
        let format = config.sample_format();
        let config: cpal::StreamConfig = config.into();
        match format {
            SampleFormat::F32 => open_as::<f32>(&device, config, log),
            SampleFormat::I16 => open_as::<i16>(&device, config, log),
            SampleFormat::I32 => open_as::<i32>(&device, config, log),
            other => Err(format!("unsupported sample format {other}")),
        }
    }

    /// Send the PC's sound to the subscribers until none are left. Windows
    /// delivers nothing while the PC is silent, and neither does this.
    pub fn capture_loop(hub: Arc<Hub>, log: Logger) {
        let mut last_error = String::new();
        while hub.snapshot().is_some() {
            let mut capture = match open(&log) {
                Ok(capture) => capture,
                Err(error) => {
                    if error != last_error {
                        log(&format!("[audio] cannot capture the PC audio: {error}"));
                        last_error = error;
                    }
                    let until = Instant::now() + Duration::from_secs(2);
                    while Instant::now() < until && !hub.peek().is_empty() {
                        std::thread::sleep(Duration::from_millis(100));
                    }
                    continue;
                }
            };
            last_error.clear();
            let mut pcm: Vec<u8> = Vec::with_capacity(CHUNK * 2);
            let mut checked = Instant::now();
            loop {
                let subscribers = hub.peek();
                if subscribers.is_empty() || capture.failed.load(Ordering::SeqCst) {
                    break;
                }
                // Follow the default output when the user picks another one.
                if checked.elapsed() > Duration::from_secs(2) {
                    checked = Instant::now();
                    if default_id() != capture.device_id {
                        break;
                    }
                }
                match capture.samples.recv_timeout(Duration::from_millis(200)) {
                    Ok(block) => capture.downsampler.push(&block, &mut pcm),
                    Err(RecvTimeoutError::Timeout) => continue,
                    Err(RecvTimeoutError::Disconnected) => break,
                }
                while pcm.len() >= CHUNK {
                    hub.broadcast(&subscribers, &payload(&pcm[..CHUNK]));
                    pcm.drain(..CHUNK);
                }
            }
            if capture.failed.load(Ordering::SeqCst) {
                std::thread::sleep(Duration::from_millis(500));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn samples(pcm: &[u8]) -> Vec<i16> {
        pcm.chunks_exact(2)
            .map(|b| i16::from_le_bytes([b[0], b[1]]))
            .collect()
    }

    #[test]
    fn keeps_the_level_and_the_length() {
        for (channels, rate) in [(2, 48000), (2, 44100), (1, 16000), (6, 96000), (1, 8000)] {
            let mut pcm = Vec::new();
            let mut down = Downsampler::new(channels, rate);
            // One second, in uneven blocks.
            let second = vec![0.5f32; channels * rate as usize];
            for block in second.chunks(channels * 333) {
                down.push(block, &mut pcm);
            }
            let out = samples(&pcm);
            assert!(out.len().abs_diff(RATE as usize) <= 1, "{rate}: {}", out.len());
            assert!(out.iter().all(|s| s.abs_diff(16384) <= 1), "{rate}");
        }
    }

    #[test]
    fn mixes_channels_and_clips_loud_input() {
        let mut pcm = Vec::new();
        let mut down = Downsampler::new(2, RATE);
        down.push(&[1.0, -1.0, 2.0, 2.0, -3.0, -3.0], &mut pcm);
        assert_eq!(samples(&pcm), [0, 32767, -32768]);
    }
}
