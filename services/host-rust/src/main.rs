//! VisionXR V2 laptop host (Rust, std-only).
//!
//! Serves the TypeScript UI and provides the small JSON surface the other
//! layers need:
//!   GET  /healthz          -> {"ok":true,"service":"visionxr-host","version":"2.0.0"}
//!   GET  /api/status       -> uptime / cast-signal presence
//!   POST /api/hand         -> {"landmarks":[[x,y,z] x21]} (or {"hands":[..]})
//!                             => {"gesture":"pinch","pinch_ratio":0.12,"hands":1}
//!   POST /api/cast/signal  -> store one WebRTC signal blob (PS5-cast relay)
//!   GET  /api/cast/signal  -> latest stored blob, or {"signal":null}
//!   GET  /*                 -> static files from the web root (no traversal)
//!
//! Usage: visionxr-host [--host 127.0.0.1] [--port 18765] [--root <dir>]
//! Default root: $VISIONXR_WEB_ROOT, else <cwd>/web-ui/dist, else
//! <cwd>/../../web-ui/dist (running from services/host-rust).

mod gesture;

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

const VERSION: &str = "2.0.0";

struct AppState {
    root: PathBuf,
    started: Instant,
    cast_signal: Mutex<Option<String>>,
    /// Live connections, capped in the accept loop so a flood of idle
    /// sockets cannot exhaust threads/file descriptors.
    active: AtomicUsize,
    /// Optional pairing token (--token / VISIONXR_TOKEN). When set, /api/*
    /// requests must carry it in the x-visionxr-token header. Off by
    /// default for trusted-LAN use; turn it on when exposing via tunnel.
    token: Option<String>,
}

/// Token gate: no configured token = open (trusted LAN); otherwise the
/// provided header must match. Content comparison is constant-time (no
/// early exit on the first differing byte); length still differs early,
/// which is acceptable — token length is not the secret.
fn token_ok(expected: Option<&str>, provided: Option<&str>) -> bool {
    match expected {
        None => true,
        Some(e) => {
            let (eb, pb) = (e.as_bytes(), provided.unwrap_or("").as_bytes());
            if eb.len() != pb.len() {
                return false;
            }
            let mut diff = 0u8;
            for i in 0..eb.len() {
                diff |= eb[i] ^ pb[i];
            }
            diff == 0
        }
    }
}

fn start_time() -> Instant {
    static START: OnceLock<Instant> = OnceLock::new();
    *START.get_or_init(Instant::now)
}

/// Extract every JSON number in order, skipping string contents so digits in
/// keys or string values are never mistaken for coordinates.
fn extract_numbers(body: &str) -> Vec<f64> {
    let bytes = body.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        let b = bytes[i];
        if b == b'"' {
            i += 1;
            while i < bytes.len() && bytes[i] != b'"' {
                if bytes[i] == b'\\' {
                    i += 1;
                }
                i += 1;
            }
            i += 1;
            continue;
        }
        let starts_number = b.is_ascii_digit()
            || (b == b'-'
                && i + 1 < bytes.len()
                && (bytes[i + 1].is_ascii_digit() || bytes[i + 1] == b'.'))
            || (b == b'.' && i + 1 < bytes.len() && bytes[i + 1].is_ascii_digit());
        if starts_number {
            let start = i;
            while i < bytes.len()
                && (bytes[i].is_ascii_digit()
                    || matches!(bytes[i], b'-' | b'+' | b'.' | b'e' | b'E'))
            {
                i += 1;
            }
            if let Ok(v) = body[start..i].parse::<f64>() {
                if v.is_finite() {
                    out.push(v);
                }
            }
        } else {
            i += 1;
        }
    }
    out
}

fn content_type(path: &Path) -> &'static str {
    match path.extension().and_then(|e| e.to_str()) {
        Some("html") => "text/html; charset=utf-8",
        Some("js") | Some("mjs") => "text/javascript; charset=utf-8",
        Some("css") => "text/css; charset=utf-8",
        Some("json") | Some("webmanifest") => "application/json",
        Some("png") => "image/png",
        Some("jpg") | Some("jpeg") => "image/jpeg",
        Some("webp") => "image/webp",
        Some("svg") => "image/svg+xml",
        Some("ico") => "image/x-icon",
        Some("wasm") => "application/wasm",
        Some("woff2") => "font/woff2",
        Some("txt") | Some("md") => "text/plain; charset=utf-8",
        _ => "application/octet-stream",
    }
}

/// Extract a header value case-insensitively by name while preserving the
/// original casing of the value (critical for tokens such as x-visionxr-token).
fn header_value(head: &str, name_lower: &str) -> Option<String> {
    for line in head.lines().skip(1) {
        if let Some((k, v)) = line.split_once(':') {
            if k.trim().eq_ignore_ascii_case(name_lower) {
                return Some(v.trim().to_string());
            }
        }
    }
    None
}

/// Parse Content-Length strictly: reject non-numeric values or conflicting
/// duplicate headers (request-smuggling defence).
fn parse_content_length(head: &str) -> Result<usize, &'static str> {
    let mut found: Option<usize> = None;
    for line in head.lines().skip(1) {
        if let Some((k, v)) = line.split_once(':') {
            if k.trim().eq_ignore_ascii_case("content-length") {
                let parsed = v
                    .trim()
                    .parse::<usize>()
                    .map_err(|_| "invalid content-length")?;
                if let Some(prev) = found {
                    if prev != parsed {
                        return Err("conflicting content-length headers");
                    }
                } else {
                    found = Some(parsed);
                }
            }
        }
    }
    Ok(found.unwrap_or(0))
}

/// Lightweight validation so /api/cast/signal never stores/echoes arbitrary
/// non-JSON payloads under application/json.
fn is_json_object(body: &str) -> bool {
    let t = body.trim();
    t.starts_with('{') && t.ends_with('}') && !t.contains('\0')
}

/// Extract a flat JSON string field (handles simple escapes).
fn extract_json_string(body: &str, field: &str) -> Option<String> {
    let needle = format!("\"{field}\"");
    let pos = body.find(&needle)?;
    let rest = body[pos + needle.len()..].trim_start();
    let rest = rest.strip_prefix(':')?.trim_start();
    let rest = rest.strip_prefix('"')?;
    let mut out = String::new();
    let mut chars = rest.chars();
    while let Some(ch) = chars.next() {
        match ch {
            '"' => return Some(out),
            '\\' => match chars.next()? {
                '"' => out.push('"'),
                '\\' => out.push('\\'),
                '/' => out.push('/'),
                'n' => out.push('\n'),
                'r' => out.push('\r'),
                't' => out.push('\t'),
                other => out.push(other),
            },
            c => out.push(c),
        }
    }
    None
}

/// Strict http/https check before handing a URL to the local Rust browser binary.
fn is_safe_browser_url(raw: &str) -> bool {
    if raw.is_empty() || raw.len() > 2048 {
        return false;
    }
    if raw.chars().any(|c| c.is_control() || c.is_whitespace()) {
        return false;
    }
    let lower = raw.to_ascii_lowercase();
    lower.starts_with("http://") || lower.starts_with("https://")
}

/// Locate the compiled open-source Rust browser (`visionxr-browser`).
fn find_rust_browser() -> Option<PathBuf> {
    let name = if cfg!(windows) {
        "visionxr-browser.exe"
    } else {
        "visionxr-browser"
    };
    let mut cands = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(repo_root) = exe
            .parent()
            .and_then(|p| p.parent())
            .and_then(|p| p.parent())
            .and_then(|p| p.parent())
            .and_then(|p| p.parent())
        {
            cands.push(
                repo_root
                    .join("apps/browser-rust/target/release")
                    .join(name),
            );
            cands.push(repo_root.join("apps/browser-rust/target/debug").join(name));
        }
        if let Some(dir) = exe.parent() {
            cands.push(dir.join(name));
        }
    }
    if let Ok(cwd) = std::env::current_dir() {
        cands.push(cwd.join("apps/browser-rust/target/release").join(name));
        cands.push(cwd.join("apps/browser-rust/target/debug").join(name));
    }
    cands.into_iter().find(|p| p.is_file())
}

fn find_servo_binary() -> Option<PathBuf> {
    let name = if cfg!(windows) { "servo.exe" } else { "servo" };
    if let Ok(path_var) = std::env::var("PATH") {
        let sep = if cfg!(windows) { ';' } else { ':' };
        for entry in path_var.split(sep) {
            let cand = PathBuf::from(entry).join(name);
            if cand.is_file() {
                return Some(cand);
            }
        }
    }
    if let Ok(cwd) = std::env::current_dir() {
        let local = cwd.join("apps/browser-rust/servo").join(name);
        if local.is_file() {
            return Some(local);
        }
    }
    None
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
            if let Ok(v) = u8::from_str_radix(hex, 16) {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(if bytes[i] == b'+' { b' ' } else { bytes[i] });
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Resolve a URL path inside `root`, rejecting `..` traversal and null bytes.
fn resolve_static(root: &Path, url_path: &str) -> Option<PathBuf> {
    let clean = percent_decode(url_path.split('?').next().unwrap_or("/"));
    if clean.contains('\0') {
        return None;
    }
    let mut out = root.to_path_buf();
    for part in clean.split('/') {
        if part.is_empty() || part == "." {
            continue;
        }
        // Reject traversal AND Windows path tricks: a part like "C:" or
        // "\Windows" would make PathBuf::push replace the root (drive-relative
        // or rooted paths), escaping it even without "..".
        if part == ".." || part.contains('\\') || part.contains(':') {
            return None;
        }
        out.push(part);
    }
    // Defence in depth: the final path must stay under the root.
    let root_abs = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
    let out_abs = out.canonicalize().unwrap_or(out.clone());
    let _ = Component::Normal; // (component check above is the real guard)
    if out_abs.exists() && !out_abs.starts_with(&root_abs) {
        return None;
    }
    if out.is_dir() || clean.is_empty() || clean.ends_with('/') {
        out.push("index.html");
    }
    Some(out)
}

fn respond(stream: &mut TcpStream, status: u16, ctype: &str, body: &[u8]) {
    let reason = match status {
        200 => "OK",
        400 => "Bad Request",
        401 => "Unauthorized",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        413 => "Payload Too Large",
        503 => "Service Unavailable",
        _ => "OK",
    };
    let header = format!(
        // no-cache: browsers must revalidate HTML/JS every load, so a fix
        // shipped to dist/ is picked up immediately instead of being
        // masked by a heuristically-cached old script.
        "HTTP/1.1 {} {}\r\nContent-Type: {}\r\nContent-Length: {}\r\nCache-Control: no-cache\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: SAMEORIGIN\r\nReferrer-Policy: strict-origin-when-cross-origin\r\nConnection: close\r\n\r\n",
        status,
        reason,
        ctype,
        body.len()
    );
    let _ = stream.write_all(header.as_bytes());
    let _ = stream.write_all(body);
    let _ = stream.flush();
}

fn respond_json(stream: &mut TcpStream, status: u16, json: &str) {
    respond(stream, status, "application/json", json.as_bytes());
}

fn handle_hand(stream: &mut TcpStream, body: &str) {
    let numbers = extract_numbers(body);
    if numbers.is_empty() || !numbers.len().is_multiple_of(63) {
        respond_json(
            stream,
            400,
            &format!(
                "{{\"error\":\"need 63 numbers per hand (21 landmarks x y z), got {}\"}}",
                numbers.len()
            ),
        );
        return;
    }
    let hands = numbers.len() / 63;
    let mut classified = Vec::with_capacity(hands);
    let mut first_ratio = 0.0;
    for (idx, chunk) in numbers.as_chunks::<63>().0.iter().enumerate() {
        let hand = gesture::hand_from_flat(chunk).expect("exactly 63 numbers");
        classified.push(gesture::classify(&hand));
        if idx == 0 {
            first_ratio = gesture::pinch_ratio(&hand);
        }
    }
    // gesture and pinch_ratio both describe the first (primary) hand, so
    // clients applying the hysteresis thresholds get a consistent pair.
    let gesture = classified[0];
    let pinch_ratio = first_ratio;
    respond_json(
        stream,
        200,
        &format!(
            "{{\"gesture\":\"{}\",\"pinch_ratio\":{:.4},\"hands\":{}}}",
            gesture, pinch_ratio, hands
        ),
    );
}

fn handle_client(mut stream: TcpStream, state: Arc<AppState>) {
    let is_loopback = stream
        .peer_addr()
        .map(|addr| addr.ip().is_loopback())
        .unwrap_or(false);
    // Bound how long a connection may keep a thread waiting for input, so
    // idle sockets (slow-loris) cannot pin threads/file descriptors forever.
    let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(10)));
    // Hard cap on the whole request (headers + body), independent of any
    // declared Content-Length a client can lie about. Hand data is tiny;
    // the cap only needs to fit a WebRTC signal blob, so 1 MiB is generous.
    const MAX_REQUEST: usize = 1_048_576;
    let mut buf = Vec::new();
    let mut chunk = [0u8; 8192];
    // Read until headers complete, then read the declared body.
    let mut header_end: Option<usize> = None;
    loop {
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => {
                buf.extend_from_slice(&chunk[..n]);
                if buf.len() > MAX_REQUEST {
                    // Over the cap before the declared body was reached.
                    respond_json(&mut stream, 413, "{\"error\":\"request too large\"}");
                    return;
                }
                if header_end.is_none() {
                    header_end = buf
                        .windows(4)
                        .position(|w| w == b"\r\n\r\n")
                        .map(|p| p + 4)
                        .or_else(|| buf.windows(2).position(|w| w == b"\n\n").map(|p| p + 2));
                }
                if let Some(he) = header_end {
                    let head = String::from_utf8_lossy(&buf[..he]).into_owned();
                    let declared = match parse_content_length(&head) {
                        Ok(n) => n,
                        Err(msg) => {
                            respond_json(&mut stream, 400, &format!("{{\"error\":\"{msg}\"}}"));
                            return;
                        }
                    };
                    // A declared body that could never fit the request cap is
                    // a lying header: reject instead of pointless buffering.
                    if declared > MAX_REQUEST || he.saturating_add(declared) > MAX_REQUEST {
                        respond_json(&mut stream, 413, "{\"error\":\"body too large\"}");
                        return;
                    }
                    if buf.len() >= he + declared {
                        break;
                    }
                }
            }
            Err(_) => return,
        }
    }
    let head_end = header_end.unwrap_or(buf.len().min(8192));
    let head = String::from_utf8_lossy(&buf[..head_end]).into_owned();
    // Chunked transfer-encoding is not decoded by this server; a request
    // that uses it must not have its chunk framing fed to the gesture maths.
    if let Some(te) = header_value(&head, "transfer-encoding") {
        if te.to_ascii_lowercase().contains("chunked") {
            respond_json(&mut stream, 400, "{\"error\":\"chunked not supported\"}");
            return;
        }
    }
    let mut parts = head.split_whitespace();
    let method = parts.next().unwrap_or("");
    let raw_path = parts.next().unwrap_or("/");
    let clean_path = raw_path.split('?').next().unwrap_or("/");
    let is_head = method.eq_ignore_ascii_case("head");
    // Optional pairing token: /api/* locked when --token/VISIONXR_TOKEN set.
    if state.token.is_some() && clean_path.starts_with("/api/") {
        let provided = header_value(&head, "x-visionxr-token");
        if !token_ok(state.token.as_deref(), provided.as_deref()) {
            respond_json(&mut stream, 401, "{\"error\":\"unauthorized\"}");
            return;
        }
    }
    let body = String::from_utf8_lossy(&buf[head_end..]).into_owned();

    // HEAD must never receive a body (clients trust Content-Length and wait
    // for bytes that never come). Static paths use metadata() to avoid loading
    // entire files into memory just to report Content-Length.
    if is_head {
        if let Some(file) = resolve_static(&state.root, raw_path) {
            if let Ok(meta) = std::fs::metadata(&file) {
                if meta.is_file() {
                    let header = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: {}\r\nContent-Length: {}\r\nCache-Control: no-cache\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: SAMEORIGIN\r\nReferrer-Policy: strict-origin-when-cross-origin\r\nConnection: close\r\n\r\n",
                        content_type(&file),
                        meta.len()
                    );
                    let _ = stream.write_all(header.as_bytes());
                    let _ = stream.flush();
                    return;
                }
            }
        }
        // Missing static file / traversal -> 404; API paths -> 405.
        let (code, reason) = if clean_path.starts_with("/api/") || clean_path == "/healthz" {
            (405, "Method Not Allowed")
        } else {
            (404, "Not Found")
        };
        let _ = stream.write_all(
            format!("HTTP/1.1 {code} {reason}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .as_bytes(),
        );
        let _ = stream.flush();
        return;
    }

    match (method, clean_path) {
        ("GET", "/healthz") => respond_json(
            &mut stream,
            200,
            &format!(
                "{{\"ok\":true,\"service\":\"visionxr-host\",\"version\":\"{}\"}}",
                VERSION
            ),
        ),
        ("GET", "/api/browser/status") => {
            let has_wry = find_rust_browser().is_some();
            let has_servo = find_servo_binary().is_some();
            let mut engines = Vec::new();
            if has_wry {
                engines.push("\"wry-webview2\"");
            }
            if has_servo {
                engines.push("\"servo\"");
            }
            let available = is_loopback && (has_wry || has_servo);
            respond_json(
                &mut stream,
                200,
                &format!(
                    "{{\"ok\":true,\"available\":{available},\"loopback\":{is_loopback},\"engines\":[{}]}}",
                    engines.join(",")
                ),
            );
        }
        ("POST", "/api/browser/open") => {
            // Security: only the laptop user on loopback may spawn desktop windows.
            if !is_loopback {
                respond_json(
                    &mut stream,
                    403,
                    "{\"error\":\"desktop browser launch is loopback-only\"}",
                );
                return;
            }
            let url = extract_json_string(&body, "url")
                .unwrap_or_else(|| "https://www.google.com/".to_string());
            if !is_safe_browser_url(&url) {
                respond_json(
                    &mut stream,
                    400,
                    "{\"error\":\"only http:// or https:// URLs are allowed\"}",
                );
                return;
            }
            let engine = extract_json_string(&body, "engine").unwrap_or_else(|| "wry".to_string());
            let launched = if engine.eq_ignore_ascii_case("servo") {
                find_servo_binary()
                    .map(|bin| std::process::Command::new(bin).arg(&url).spawn().is_ok())
                    .unwrap_or(false)
            } else {
                find_rust_browser()
                    .map(|bin| {
                        std::process::Command::new(bin)
                            .args(["--url", &url])
                            .spawn()
                            .is_ok()
                    })
                    .unwrap_or(false)
            };
            if launched {
                respond_json(&mut stream, 200, "{\"ok\":true}");
            } else {
                respond_json(
                    &mut stream,
                    404,
                    "{\"error\":\"visionxr-browser binary not found\"}",
                );
            }
        }
        ("GET", "/api/status") => {
            let has_signal = state
                .cast_signal
                .lock()
                .map(|g| g.is_some())
                .unwrap_or(false);
            respond_json(
                &mut stream,
                200,
                &format!(
                    "{{\"ok\":true,\"service\":\"visionxr-host\",\"version\":\"{}\",\"uptime_s\":{},\"cast_signal_present\":{}}}",
                    VERSION,
                    state.started.elapsed().as_secs(),
                    has_signal
                ),
            );
        }
        ("POST", "/api/hand") => handle_hand(&mut stream, &body),
        ("POST", "/api/cast/signal") => {
            if !is_json_object(&body) {
                respond_json(&mut stream, 400, "{\"error\":\"expected JSON object\"}");
                return;
            }
            if let Ok(mut slot) = state.cast_signal.lock() {
                *slot = Some(body.trim().to_string());
            }
            respond_json(&mut stream, 200, "{\"ok\":true}");
        }
        ("DELETE", "/api/cast/signal") => {
            if let Ok(mut slot) = state.cast_signal.lock() {
                *slot = None;
            }
            respond_json(&mut stream, 200, "{\"ok\":true}");
        }
        ("GET", "/api/cast/signal") => {
            let slot = state.cast_signal.lock().ok().and_then(|g| g.clone());
            match slot {
                Some(raw) => respond_json(&mut stream, 200, &raw),
                None => respond_json(&mut stream, 200, "{\"signal\":null}"),
            }
        }
        ("GET", _) => match resolve_static(&state.root, raw_path) {
            Some(file) => match std::fs::read(&file) {
                Ok(bytes) => respond(&mut stream, 200, content_type(&file), &bytes),
                Err(_) => respond_json(&mut stream, 404, "{\"error\":\"not found\"}"),
            },
            None => respond_json(&mut stream, 404, "{\"error\":\"not found\"}"),
        },
        _ => respond_json(&mut stream, 405, "{\"error\":\"method not allowed\"}"),
    }
}

fn default_root() -> PathBuf {
    if let Ok(v) = std::env::var("VISIONXR_WEB_ROOT") {
        if !v.is_empty() {
            return PathBuf::from(v);
        }
    }
    let cwd = std::env::current_dir().unwrap_or_else(|_| PathBuf::from("."));
    for cand in ["web-ui/dist", "../../web-ui/dist", "../web-ui/dist"] {
        let p = cwd.join(cand);
        if p.is_dir() {
            return p;
        }
    }
    cwd.join("web-ui/dist")
}

fn parse_arg(args: &[String], name: &str) -> Option<String> {
    if let Some(w) = args.windows(2).find(|w| w[0] == name) {
        return Some(w[1].clone());
    }
    // Also accept --name=value (avoids quoting issues for paths with spaces).
    let prefix = format!("{name}=");
    args.iter()
        .find_map(|a| a.strip_prefix(&prefix))
        .map(|v| v.to_string())
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let host = parse_arg(&args, "--host").unwrap_or_else(|| "127.0.0.1".into());
    let port: u16 = parse_arg(&args, "--port")
        .and_then(|v| v.parse().ok())
        .unwrap_or(18765);
    let root = parse_arg(&args, "--root")
        .map(PathBuf::from)
        .unwrap_or_else(default_root);
    let token = parse_arg(&args, "--token")
        .or_else(|| std::env::var("VISIONXR_TOKEN").ok())
        .filter(|t| !t.is_empty());

    let state = Arc::new(AppState {
        root: root.clone(),
        started: start_time(),
        cast_signal: Mutex::new(None),
        active: AtomicUsize::new(0),
        token,
    });

    let listener = TcpListener::bind((host.as_str(), port))
        .unwrap_or_else(|e| panic!("bind {host}:{port} failed: {e}"));
    println!(
        "visionxr-host v{VERSION} listening on http://{host}:{port}/ (web root: {})",
        root.display()
    );
    println!("health: http://{host}:{port}/healthz  hand api: POST /api/hand");
    println!(
        "api token: {}",
        if state.token.is_some() {
            "on (x-visionxr-token header required for /api/*)"
        } else {
            "off"
        }
    );

    for stream in listener.incoming() {
        match stream {
            Ok(s) => {
                // Cap concurrent connections: send 503 cleanly instead of silent reset.
                if state.active.fetch_add(1, Ordering::SeqCst) >= 64 {
                    state.active.fetch_sub(1, Ordering::SeqCst);
                    let mut busy = s;
                    let _ = busy.set_write_timeout(Some(Duration::from_secs(2)));
                    respond_json(&mut busy, 503, "{\"error\":\"server busy\"}");
                    continue;
                }
                let st = Arc::clone(&state);
                std::thread::spawn(move || {
                    handle_client(s, Arc::clone(&st));
                    st.active.fetch_sub(1, Ordering::SeqCst);
                });
            }
            Err(e) => eprintln!("accept error: {e}"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_numbers_in_order() {
        let v = extract_numbers(r#"{"landmarks":[[0.5,-1.25,3e-1],[4,.5,0]]}"#);
        assert_eq!(v, vec![0.5, -1.25, 0.3, 4.0, 0.5, 0.0]);
    }

    #[test]
    fn ignores_digits_in_keys_and_strings() {
        let v = extract_numbers(r#"{"session":42,"note":"v2","landmark_1":[[1,2,3]]}"#);
        assert_eq!(v, vec![42.0, 1.0, 2.0, 3.0]);
        // A body with no coordinate array yields far fewer than 63 numbers,
        // even though its keys and strings are full of digits.
        let noisy = extract_numbers(r#"{"h2":1,"v3":"a4b5","n6":[7]}"#);
        assert_eq!(noisy, vec![1.0, 7.0]);
    }

    #[test]
    fn static_path_rejects_traversal() {
        let root = Path::new("web-ui/dist");
        assert!(resolve_static(root, "/../secret.txt").is_none());
        assert!(resolve_static(root, "/%2e%2e/secret.txt").is_none());
        // Windows-style escapes: drive letters and backslashes must not let
        // PathBuf::push replace the root.
        assert!(resolve_static(root, "/C:/Windows/win.ini").is_none());
        assert!(resolve_static(root, "/%5C..%5Csecret.txt").is_none());
        let ok = resolve_static(root, "/index.html").expect("inside root");
        assert!(ok.ends_with("index.html"));
        let idx = resolve_static(root, "/").expect("root index");
        assert!(idx.ends_with("index.html"));
    }

    #[test]
    fn token_gate() {
        // No token configured: open (trusted LAN default).
        assert!(token_ok(None, None));
        assert!(token_ok(None, Some("anything")));
        // Token configured: exact match required.
        assert!(token_ok(Some("s3cret"), Some("s3cret")));
        assert!(!token_ok(Some("s3cret"), Some("wrong")));
        assert!(!token_ok(Some("s3cret"), None));
        assert!(!token_ok(Some(""), Some("x")));
    }

    #[test]
    fn header_preserves_token_case() {
        let head =
            "POST /api/hand HTTP/1.1\r\nHost: localhost\r\nX-VisionXR-Token: AbC-123_XyZ\r\n\r\n";
        assert_eq!(
            header_value(head, "x-visionxr-token").as_deref(),
            Some("AbC-123_XyZ")
        );
        assert!(token_ok(
            Some("AbC-123_XyZ"),
            header_value(head, "x-visionxr-token").as_deref()
        ));
    }

    #[test]
    fn content_length_validation_and_json_guard() {
        assert_eq!(
            parse_content_length("POST / HTTP/1.1\r\nContent-Length: 42\r\n\r\n"),
            Ok(42)
        );
        assert_eq!(parse_content_length("GET / HTTP/1.1\r\n\r\n"), Ok(0));
        assert!(parse_content_length("POST / HTTP/1.1\r\nContent-Length: abc\r\n\r\n").is_err());
        assert!(parse_content_length(
            "POST / HTTP/1.1\r\nContent-Length: 10\r\nContent-Length: 20\r\n\r\n"
        )
        .is_err());
        assert!(is_json_object(r#"{"type":"offer","sdp":"v=0"}"#));
        assert!(!is_json_object("not json"));
        assert!(!extract_numbers("[1, 1e999, 2]").contains(&f64::INFINITY));
        assert!(resolve_static(Path::new("web-ui/dist"), "/index%00.html").is_none());
    }

    #[test]
    fn browser_api_url_and_json_helpers() {
        assert_eq!(
            extract_json_string(r#"{"url":"https://www.google.com/","engine":"wry"}"#, "url")
                .as_deref(),
            Some("https://www.google.com/")
        );
        assert_eq!(
            extract_json_string(r#"{"url":"https://example.com\/a"}"#, "url").as_deref(),
            Some("https://example.com/a")
        );
        assert!(is_safe_browser_url("https://www.youtube.com/watch?v=abc"));
        assert!(is_safe_browser_url("http://127.0.0.1:18765/"));
        assert!(!is_safe_browser_url("javascript:alert(1)"));
        assert!(!is_safe_browser_url("file:///etc/passwd"));
        assert!(!is_safe_browser_url("https://example.com/ a"));
        assert!(!is_safe_browser_url("https://example.com/\r\nx"));
    }
}
