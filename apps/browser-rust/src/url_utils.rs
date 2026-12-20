//! Pure URL validation, normalization, and safety helpers for visionxr-browser.

use url::Url;

pub const DEFAULT_HOME_URL: &str = "https://www.google.com/";
pub const DEFAULT_SEARCH_TEMPLATE: &str = "https://www.google.com/search?q={q}";

const BLOCKED_SCHEMES: &[&str] = &[
    "javascript:",
    "data:",
    "vbscript:",
    "file:",
    "content:",
    "blob:",
];

fn scheme_probe(raw: &str) -> String {
    raw.chars()
        .filter(|c| !matches!(c, '\t' | '\r' | '\n'))
        .collect::<String>()
        .trim()
        .to_ascii_lowercase()
}

/// True only for http:// or https:// URLs without control characters.
pub fn is_safe_http_url(raw: &str) -> bool {
    if raw.is_empty() || raw.len() > 4096 {
        return false;
    }
    if raw.chars().any(|c| matches!(c, '\r' | '\n' | '\0')) {
        return false;
    }
    let probe = scheme_probe(raw);
    if BLOCKED_SCHEMES.iter().any(|s| probe.starts_with(s)) {
        return false;
    }
    match Url::parse(raw.trim()) {
        Ok(u) => matches!(u.scheme(), "http" | "https"),
        Err(_) => false,
    }
}

/// Percent-encode a query component using RFC 3986 unreserved bytes.
pub fn encode_query_component(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for b in input.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else if b == b' ' {
            out.push('+');
        } else {
            out.push('%');
            out.push_str(&format!("{b:02X}"));
        }
    }
    out
}

/// Normalize user input from the address bar or CLI into a safe http/https URL.
/// Plain text searches default to Google. Blocked schemes return None.
pub fn normalize_address(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 4096 {
        return None;
    }
    if trimmed.chars().any(|c| matches!(c, '\r' | '\n' | '\0')) {
        return None;
    }
    let probe = scheme_probe(trimmed);
    if BLOCKED_SCHEMES.iter().any(|s| probe.starts_with(s)) {
        return None;
    }
    if probe.starts_with("http://") || probe.starts_with("https://") {
        let parsed = Url::parse(trimmed).ok()?;
        return matches!(parsed.scheme(), "http" | "https").then(|| parsed.to_string());
    }
    let host_part = trimmed
        .split('/')
        .next()
        .unwrap_or("")
        .split('?')
        .next()
        .unwrap_or("");
    let is_local = host_part.eq_ignore_ascii_case("localhost")
        || host_part.to_ascii_lowercase().starts_with("localhost:")
        || is_ipv4_host(host_part);
    if is_local {
        let cand = format!("http://{trimmed}");
        return is_safe_http_url(&cand).then_some(cand);
    }
    if !trimmed.contains(' ') && host_part.contains('.') {
        let cand = format!("https://{trimmed}");
        if is_safe_http_url(&cand) {
            return Url::parse(&cand).ok().map(|u| u.to_string());
        }
    }
    Some(DEFAULT_SEARCH_TEMPLATE.replace("{q}", &encode_query_component(trimmed)))
}

fn is_ipv4_host(host_port: &str) -> bool {
    let host = host_port.split(':').next().unwrap_or("");
    let parts: Vec<&str> = host.split('.').collect();
    parts.len() == 4 && parts.iter().all(|p| p.parse::<u8>().is_ok())
}

/// Security label shown next to the address bar.
pub fn security_badge(url: &str) -> &'static str {
    match Url::parse(url) {
        Ok(u) if u.scheme() == "https" => "HTTPS",
        Ok(u) if u.scheme() == "http" => {
            if matches!(u.host_str(), Some("127.0.0.1" | "localhost" | "::1")) {
                "Local"
            } else {
                "HTTP"
            }
        }
        _ => "—",
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_urls_localhost_and_search() {
        assert_eq!(
            normalize_address("example.com").as_deref(),
            Some("https://example.com/")
        );
        assert_eq!(
            normalize_address("https://github.com/dhalid423-droid/VisionXR").as_deref(),
            Some("https://github.com/dhalid423-droid/VisionXR")
        );
        assert_eq!(
            normalize_address("localhost:18765").as_deref(),
            Some("http://localhost:18765")
        );
        assert_eq!(
            normalize_address("127.0.0.1:18765/?demo=1").as_deref(),
            Some("http://127.0.0.1:18765/?demo=1")
        );
        assert_eq!(
            normalize_address("rust servo browser").as_deref(),
            Some("https://www.google.com/search?q=rust+servo+browser")
        );
    }

    #[test]
    fn blocks_unsafe_schemes_and_control_chars() {
        assert_eq!(normalize_address("javascript:alert(1)"), None);
        assert_eq!(normalize_address("java\tscript:alert(1)"), None);
        assert_eq!(normalize_address("data:text/html,hi"), None);
        assert_eq!(normalize_address("file:///C:/Windows/win.ini"), None);
        assert_eq!(
            normalize_address("https://example.com/\r\nX-Inject:1"),
            None
        );
        assert!(!is_safe_http_url("ftp://example.com/"));
        assert!(is_safe_http_url("https://www.youtube.com/"));
    }

    #[test]
    fn classifies_security_badge() {
        assert_eq!(security_badge("https://example.com/"), "HTTPS");
        assert_eq!(security_badge("http://127.0.0.1:18765/"), "Local");
        assert_eq!(security_badge("http://example.com/"), "HTTP");
    }
}
