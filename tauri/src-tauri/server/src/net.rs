//! LAN address detection for the pairing URL.

use std::net::UdpSocket;
use std::time::Duration;

use crate::util::run;

/// Best-effort LAN IPv4 address (works on Windows, macOS and Linux).
fn primary_ipv4() -> Option<String> {
    let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("10.255.255.255:1").ok()?;
    Some(sock.local_addr().ok()?.ip().to_string())
}

/// (interface, address) pairs of the interfaces that are up.
pub fn detect_ipv4_addresses() -> Vec<(String, String)> {
    if crate::util::which("ip").is_none() {
        return primary_ipv4()
            .map(|ip| vec![("lan".to_string(), ip)])
            .unwrap_or_default();
    }
    let output = run(
        &["ip", "-4", "-o", "addr", "show", "scope", "global"],
        Duration::from_secs(4),
    );
    const IGNORED: [&str; 5] = ["docker", "br-", "veth", "virbr", "lo"];
    let mut result = Vec::new();
    for line in output.lines() {
        let parts: Vec<&str> = line.split_whitespace().collect();
        if parts.len() < 4 || parts[2] != "inet" {
            continue;
        }
        let iface = parts[1];
        if IGNORED.iter().any(|prefix| iface.starts_with(prefix)) {
            continue;
        }
        if let Ok(state) = std::fs::read_to_string(format!("/sys/class/net/{iface}/operstate")) {
            if state.trim() == "down" {
                continue;
            }
        }
        let address = parts[3].split('/').next().unwrap_or_default();
        result.push((iface.to_string(), address.to_string()));
    }
    if result.is_empty() && !cfg!(target_os = "linux") {
        if let Some(ip) = primary_ipv4() {
            result.push(("lan".to_string(), ip));
        }
    }
    result
}

fn interface_rank(name: &str) -> u8 {
    let starts = |prefixes: &[&str]| prefixes.iter().any(|p| name.starts_with(p));
    if starts(&["usb", "rndis"]) {
        0
    } else if starts(&["enp", "eth", "en"]) {
        1
    } else if starts(&["wlp", "wlan", "wl"]) {
        2
    } else if name.starts_with("tailscale") {
        4
    } else {
        3
    }
}

/// The URL the phone should open: USB tethering first, then Ethernet, Wi-Fi,
/// other interfaces and Tailscale last.
pub fn preferred_pair_url(port: u16) -> String {
    pair_url_from(detect_ipv4_addresses(), port)
}

/// Preferred pairing URL with the token query the phone must present.
pub fn pair_url_with_token(port: u16, token: &str) -> String {
    format!("{}?t={token}", preferred_pair_url(port))
}

pub fn pair_url_from(mut addresses: Vec<(String, String)>, port: u16) -> String {
    if addresses.is_empty() {
        return format!("http://127.0.0.1:{port}/");
    }
    addresses.sort_by(|a, b| (interface_rank(&a.0), &a.0).cmp(&(interface_rank(&b.0), &b.0)));
    format!("http://{}:{port}/", addresses[0].1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn usb_beats_wifi_beats_tailscale() {
        let list = |items: &[(&str, &str)]| {
            items
                .iter()
                .map(|(a, b)| (a.to_string(), b.to_string()))
                .collect::<Vec<_>>()
        };
        assert_eq!(
            pair_url_from(
                list(&[
                    ("tailscale0", "100.1.1.1"),
                    ("wlp2s0", "192.168.1.5"),
                    ("usb0", "10.0.0.2")
                ]),
                8090
            ),
            "http://10.0.0.2:8090/"
        );
        assert_eq!(
            pair_url_from(
                list(&[("tailscale0", "100.1.1.1"), ("wlp2s0", "192.168.1.5")]),
                1
            ),
            "http://192.168.1.5:1/"
        );
        assert_eq!(pair_url_from(vec![], 8090), "http://127.0.0.1:8090/");
    }

    #[test]
    fn token_is_added_to_the_preferred_url() {
        let url = pair_url_with_token(8090, "0123456789abcdef0123456789abcdef");
        assert!(url.ends_with("/?t=0123456789abcdef0123456789abcdef"), "{url}");
        assert!(url.starts_with("http://"), "{url}");
    }
}
