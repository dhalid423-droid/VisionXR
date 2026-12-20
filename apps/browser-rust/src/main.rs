//! VisionXR open-source Rust desktop browser (`visionxr-browser`).
//!
//! Architecture:
//!   - Dual child-WebView shell powered by `wry` (Apache-2.0/MIT) + `tao`
//!     using Windows' system Microsoft Edge WebView2 Runtime (Chromium).
//!   - Top 52 px child WebView (`chrome.html`): trusted Liquid Glass toolbar
//!     talking to Rust via IPC.
//!   - Bottom child WebView (`content`): real, full-featured browser surface
//!     with ZERO IPC bridge exposed to websites, strict http/https scheme
//!     filtering, TLS validation (never bypassed), DevTools toggle, and
//!     optional handoff to the pure-Rust Servo engine (`servo.exe`).
//!
//! Note: No X-Frame-Options/CSP/CORS bypasses and no HTML fetch proxy are used.

mod url_utils;

use std::path::PathBuf;
use std::process::Command;
use std::sync::{Arc, Mutex};

use tao::dpi::{LogicalPosition, LogicalSize};
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoopBuilder};
use tao::window::WindowBuilder;
use wry::dpi::Position;
use wry::dpi::Size;
use wry::{NewWindowResponse, Rect, WebViewBuilder};

use url_utils::{is_safe_http_url, normalize_address, security_badge, DEFAULT_HOME_URL};

const TOOLBAR_HEIGHT: f64 = 52.0;

#[derive(Debug, Clone)]
enum UserEvent {
    Back,
    Forward,
    Reload,
    Home,
    Navigate(String),
    External(String),
    OpenServo(String),
    DevTools,
    UrlChanged(String),
    TitleChanged(String),
}

fn find_servo_binary() -> Option<PathBuf> {
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            for rel in ["servo.exe", "servo/servo.exe", "../../servo/servo.exe"] {
                let p = dir.join(rel);
                if p.is_file() {
                    return Some(p);
                }
            }
        }
    }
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
    None
}

fn spawn_servo(url: &str) -> bool {
    if !is_safe_http_url(url) {
        return false;
    }
    let Some(bin) = find_servo_binary() else {
        return false;
    };
    Command::new(bin).arg(url).spawn().is_ok()
}

fn open_external(url: &str) {
    if !is_safe_http_url(url) {
        return;
    }
    #[cfg(target_os = "windows")]
    {
        let _ = Command::new("rundll32")
            .args(["url.dll,FileProtocolHandler", url])
            .spawn();
    }
    #[cfg(target_os = "macos")]
    {
        let _ = Command::new("open").arg(url).spawn();
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        let _ = Command::new("xdg-open").arg(url).spawn();
    }
}

fn parse_flag(args: &[String], flag: &str) -> Option<String> {
    args.windows(2)
        .find(|w| w[0] == flag)
        .map(|w| w[1].clone())
        .or_else(|| {
            let prefix = format!("{flag}=");
            args.iter()
                .find_map(|a| a.strip_prefix(&prefix).map(str::to_string))
        })
}

fn main() -> wry::Result<()> {
    let args: Vec<String> = std::env::args().collect();
    let servo_bin = find_servo_binary();

    if args.iter().any(|a| a == "--check") {
        let info = serde_json::json!({
            "ok": true,
            "name": "visionxr-browser",
            "version": env!("CARGO_PKG_VERSION"),
            "engine": "wry-webview2",
            "servo_available": servo_bin.is_some(),
        });
        println!("{info}");
        return Ok(());
    }

    let initial_url = parse_flag(&args, "--url")
        .and_then(|u| normalize_address(&u))
        .unwrap_or_else(|| DEFAULT_HOME_URL.to_string());

    if let Some(engine) = parse_flag(&args, "--engine") {
        if engine.eq_ignore_ascii_case("servo") && spawn_servo(&initial_url) {
            return Ok(());
        }
    }

    let servo_available = servo_bin.is_some();
    let current_url = Arc::new(Mutex::new(initial_url.clone()));

    let event_loop = EventLoopBuilder::<UserEvent>::with_user_event().build();
    let proxy = event_loop.create_proxy();

    let window = WindowBuilder::new()
        .with_title("VisionXR Browser")
        .with_inner_size(LogicalSize::new(1240.0, 820.0))
        .with_min_inner_size(LogicalSize::new(540.0, 380.0))
        .build(&event_loop)
        .expect("failed to create browser window");

    let initial_logical = window.inner_size().to_logical::<f64>(window.scale_factor());

    // 1. Trusted Liquid Glass toolbar child WebView (IPC allowed ONLY here).
    let ipc_proxy = proxy.clone();
    let toolbar = WebViewBuilder::new()
        .with_html(include_str!("chrome.html"))
        .with_bounds(Rect {
            position: Position::Logical(LogicalPosition::new(0.0, 0.0)),
            size: Size::Logical(LogicalSize::new(initial_logical.width, TOOLBAR_HEIGHT)),
        })
        .with_ipc_handler(move |req| {
            let Ok(v) = serde_json::from_str::<serde_json::Value>(req.body()) else {
                return;
            };
            let kind = v.get("type").and_then(|x| x.as_str()).unwrap_or("");
            let val = v
                .get("value")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string();
            let ev = match kind {
                "back" => UserEvent::Back,
                "forward" => UserEvent::Forward,
                "reload" => UserEvent::Reload,
                "home" => UserEvent::Home,
                "navigate" => UserEvent::Navigate(val),
                "external" => UserEvent::External(val),
                "servo" => UserEvent::OpenServo(val),
                "devtools" => UserEvent::DevTools,
                _ => return,
            };
            let _ = ipc_proxy.send_event(ev);
        })
        .build_as_child(&window)?;

    // 2. Real content browser child WebView (ZERO IPC / JS bridge exposed).
    let nav_proxy = proxy.clone();
    let popup_proxy = proxy.clone();
    let title_proxy = proxy.clone();
    let content = WebViewBuilder::new()
        .with_url(&initial_url)
        .with_devtools(true)
        .with_bounds(Rect {
            position: Position::Logical(LogicalPosition::new(0.0, TOOLBAR_HEIGHT)),
            size: Size::Logical(LogicalSize::new(
                initial_logical.width,
                (initial_logical.height - TOOLBAR_HEIGHT).max(1.0),
            )),
        })
        .with_navigation_handler(move |url| {
            if url == "about:blank" {
                return true;
            }
            if is_safe_http_url(&url) {
                let _ = nav_proxy.send_event(UserEvent::UrlChanged(url));
                true
            } else {
                false
            }
        })
        .with_new_window_req_handler(move |url, _features| {
            if is_safe_http_url(&url) {
                let _ = popup_proxy.send_event(UserEvent::Navigate(url));
            }
            NewWindowResponse::Deny
        })
        .with_document_title_changed_handler(move |title| {
            let _ = title_proxy.send_event(UserEvent::TitleChanged(title));
        })
        .build_as_child(&window)?;

    let sync_chrome = move |tb: &wry::WebView, url: &str| {
        let badge = security_badge(url);
        let u_json = serde_json::to_string(url).unwrap_or_else(|_| "\"\"".to_string());
        let b_json = serde_json::to_string(badge).unwrap_or_else(|_| "\"\"".to_string());
        let js = format!("window.__setChromeState && window.__setChromeState({u_json}, {b_json}, {servo_available});");
        let _ = tb.evaluate_script(&js);
    };
    sync_chrome(&toolbar, &initial_url);

    let mut devtools_open = false;

    event_loop.run(move |event, _, control_flow| {
        *control_flow = ControlFlow::Wait;
        match event {
            Event::WindowEvent {
                event: WindowEvent::CloseRequested,
                ..
            } => {
                *control_flow = ControlFlow::Exit;
            }
            Event::WindowEvent {
                event: WindowEvent::Resized(phys),
                ..
            } => {
                let logical = phys.to_logical::<f64>(window.scale_factor());
                let _ = toolbar.set_bounds(Rect {
                    position: Position::Logical(LogicalPosition::new(0.0, 0.0)),
                    size: Size::Logical(LogicalSize::new(logical.width, TOOLBAR_HEIGHT)),
                });
                let _ = content.set_bounds(Rect {
                    position: Position::Logical(LogicalPosition::new(0.0, TOOLBAR_HEIGHT)),
                    size: Size::Logical(LogicalSize::new(
                        logical.width,
                        (logical.height - TOOLBAR_HEIGHT).max(1.0),
                    )),
                });
            }
            Event::UserEvent(ev) => match ev {
                UserEvent::Back => {
                    let _ = content.evaluate_script("history.back()");
                }
                UserEvent::Forward => {
                    let _ = content.evaluate_script("history.forward()");
                }
                UserEvent::Reload => {
                    let _ = content.evaluate_script("location.reload()");
                }
                UserEvent::Home => {
                    if let Ok(mut u) = current_url.lock() {
                        *u = DEFAULT_HOME_URL.to_string();
                    }
                    let _ = content.load_url(DEFAULT_HOME_URL);
                    sync_chrome(&toolbar, DEFAULT_HOME_URL);
                }
                UserEvent::Navigate(raw) => {
                    if let Some(safe) = normalize_address(&raw) {
                        if let Ok(mut u) = current_url.lock() {
                            *u = safe.clone();
                        }
                        let _ = content.load_url(&safe);
                        sync_chrome(&toolbar, &safe);
                    }
                }
                UserEvent::External(raw) => {
                    let fallback = current_url.lock().map(|u| u.clone()).unwrap_or_default();
                    let target = normalize_address(&raw).unwrap_or(fallback);
                    open_external(&target);
                }
                UserEvent::OpenServo(raw) => {
                    let fallback = current_url.lock().map(|u| u.clone()).unwrap_or_default();
                    let target = normalize_address(&raw).unwrap_or(fallback);
                    let _ = spawn_servo(&target);
                }
                UserEvent::DevTools => {
                    if devtools_open {
                        content.close_devtools();
                        devtools_open = false;
                    } else {
                        content.open_devtools();
                        devtools_open = true;
                    }
                }
                UserEvent::UrlChanged(u) => {
                    if let Ok(mut cur) = current_url.lock() {
                        *cur = u.clone();
                    }
                    sync_chrome(&toolbar, &u);
                }
                UserEvent::TitleChanged(t) => {
                    let label = if t.trim().is_empty() {
                        "VisionXR Browser".to_string()
                    } else {
                        format!("{t} — VisionXR Browser")
                    };
                    window.set_title(&label);
                }
            },
            _ => {}
        }
    });
}
