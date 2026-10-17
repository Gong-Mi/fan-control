//! fanctld — root fan controller daemon.
//!
//! Polls thermal zones and the fan PWM node directly (no shell), evaluates the
//! temperature→PWM curve, writes duty, and serves the Android app over an
//! abstract Unix socket. The app is a client: it sends config and reads status.

use std::fs;
use std::io::{BufRead, BufReader, Write};
#[cfg(target_os = "android")]
use std::os::android::net::SocketAddrExt;
#[cfg(target_os = "linux")]
use std::os::linux::net::SocketAddrExt;
use std::os::unix::net::{SocketAddr, UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const SAFE_PWM: i32 = 80;
const MAX_STEP: i32 = 8;
const TEMP_STALE_MS: u128 = 10_000;
const IDLE_RELEASE_MS: u128 = 30_000;
const SLOT_COUNT: usize = 8;

#[derive(Clone, Copy, PartialEq)]
enum Mode {
    Auto,
    Manual,
    System,
}

impl Mode {
    fn parse(s: &str) -> Option<Mode> {
        match s {
            "auto" => Some(Mode::Auto),
            "manual" => Some(Mode::Manual),
            "system" => Some(Mode::System),
            _ => None,
        }
    }
    fn name(self) -> &'static str {
        match self {
            Mode::Auto => "auto",
            Mode::Manual => "manual",
            Mode::System => "system",
        }
    }
}

#[derive(Clone)]
struct Curve {
    pts: Vec<(f32, f32)>,
}

impl Curve {
    fn default_curve() -> Curve {
        Curve {
            pts: vec![
                (35.0, 0.0),
                (40.0, 30.0),
                (45.0, 55.0),
                (50.0, 75.0),
                (55.0, 88.0),
                (60.0, 100.0),
                (75.0, 100.0),
            ],
        }
    }

    fn parse(raw: &str) -> Result<Curve, String> {
        let mut pts = Vec::new();
        for part in raw.split(';') {
            let part = part.trim();
            if part.is_empty() {
                continue;
            }
            let mut it = part.split(',');
            let t = it.next().ok_or("bad point")?;
            let p = it.next().ok_or("bad point")?;
            if it.next().is_some() {
                return Err("bad point".into());
            }
            let t: f32 = t.trim().parse().map_err(|_| "bad temp")?;
            let p: f32 = p.trim().parse().map_err(|_| "bad pwm")?;
            if !(20.0..=110.0).contains(&t) || !(0.0..=100.0).contains(&p) {
                return Err("point out of range".into());
            }
            pts.push((t, p));
        }
        if pts.len() < 2 || pts.len() > 12 {
            return Err("need 2..12 points".into());
        }
        pts.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap());
        for i in 1..pts.len() {
            if pts[i].0 <= pts[i - 1].0 {
                return Err("temps must increase".into());
            }
            if pts[i].1 < pts[i - 1].1 {
                return Err("pwm must not decrease".into());
            }
        }
        Ok(Curve { pts })
    }

    fn pwm_at(&self, temp: f32) -> i32 {
        if self.pts.len() < 2 {
            return 0;
        }
        if temp <= self.pts[0].0 {
            return self.pts[0].1.round() as i32;
        }
        let last = self.pts.len() - 1;
        if temp >= self.pts[last].0 {
            return self.pts[last].1.round() as i32;
        }
        for i in 0..last {
            let (t1, p1) = self.pts[i];
            let (t2, p2) = self.pts[i + 1];
            if temp >= t1 && temp <= t2 {
                let ratio = (temp - t1) / (t2 - t1);
                return (p1 + ratio * (p2 - p1)).round() as i32;
            }
        }
        0
    }
}

struct Fan {
    pwm: PathBuf,
}

struct State {
    mode: Mode,
    manual_pwm: i32,
    boost: bool,
    suspended: bool,
    slot: usize,
    interval_ms: u64,
    curve: Curve,
    pwm: i32,
    temp: i32,
    temp_valid: bool,
    last_temp_ok: Option<Instant>,
    target: i32,
    last_applied: i32,
    note: String,
    running: bool,
    last_client: Instant,
    fan: Option<Fan>,
    zones: Vec<Vec<String>>,
}

fn slot_for(type_name: &str) -> Option<usize> {
    let t = type_name.to_ascii_lowercase();
    if t.starts_with("cpu-") {
        return Some(0);
    }
    if t.starts_with("gpu") {
        return Some(2);
    }
    if t == "bms" || t.contains("battery") {
        return Some(3);
    }
    if t.contains("charger") {
        return Some(4);
    }
    if t.starts_with("pmic") {
        return Some(5);
    }
    if t.contains("fan") {
        return Some(6);
    }
    if t.starts_with("mtktsap") || t.starts_with("soc-") || t.starts_with("soc_") {
        return Some(1);
    }
    if t.contains("skin") || t.contains("quiet") || t.contains("shell") || t.contains("back") {
        return Some(7);
    }
    None
}

fn discover_zones() -> Vec<Vec<String>> {
    let mut slots: Vec<Vec<String>> = vec![Vec::new(); SLOT_COUNT];
    if let Ok(entries) = fs::read_dir("/sys/class/thermal") {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if !name.starts_with("thermal_zone") {
                continue;
            }
            let type_name = fs::read_to_string(entry.path().join("type"))
                .unwrap_or_default()
                .trim()
                .to_string();
            if let Some(slot) = slot_for(&type_name) {
                slots[slot].push(name);
            }
        }
    }
    slots
}

fn find_fan() -> Option<Fan> {
    fn walk(dir: &Path, depth: usize, found: &mut Vec<PathBuf>) {
        if depth == 0 {
            return;
        }
        if let Ok(entries) = fs::read_dir(dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if !path.is_dir() {
                    continue;
                }
                let is_fan = path
                    .file_name()
                    .and_then(|n| n.to_str())
                    .map(|n| n.ends_with(":xiaomi_fan"))
                    .unwrap_or(false);
                if is_fan && path.join("pwm_duty").exists() {
                    found.push(path.clone());
                }
                walk(&path, depth - 1, found);
            }
        }
    }
    let mut found = Vec::new();
    walk(Path::new("/sys/devices/platform"), 3, &mut found);
    // Prefer the ODM instance when both ODM and SOC nodes exist.
    found.sort_by_key(|p| if p.to_string_lossy().contains("odm:") { 0 } else { 1 });
    found.first().map(|p| Fan {
        pwm: p.join("pwm_duty"),
    })
}

fn read_zone(zone: &str) -> Option<i32> {
    let raw = fs::read_to_string(format!("/sys/class/thermal/{}/temp", zone)).ok()?;
    let milli: i64 = raw.trim().parse().ok()?;
    if !(1000..=200000).contains(&milli) {
        return None;
    }
    Some((milli / 1000) as i32)
}

fn read_slot(zones: &[Vec<String>], slot: usize) -> Option<i32> {
    let list = zones.get(slot)?;
    let mut max = None;
    for zone in list {
        if let Some(t) = read_zone(zone) {
            max = Some(max.map_or(t, |m: i32| m.max(t)));
        }
    }
    max
}

fn write_pwm(path: &Path, value: i32) -> Result<i32, String> {
    fs::write(path, format!("{}\n", value)).map_err(|e| e.to_string())?;
    let actual = fs::read_to_string(path)
        .map_err(|e| e.to_string())?
        .trim()
        .parse::<i32>()
        .map_err(|e| e.to_string())?;
    Ok(actual)
}

fn set_system_control(enable: bool) {
    let _ = Command::new("/system/bin/settings")
        .args([
            "put",
            "system",
            "cooling_fan_enable",
            if enable { "1" } else { "0" },
        ])
        .output();
}

fn slew(current: i32, target: i32) -> i32 {
    if current < 0 {
        return target;
    }
    if (target - current).abs() <= MAX_STEP {
        return target;
    }
    current + (target - current).signum() * MAX_STEP
}

fn tick(st: &mut State) {
    let temp = read_slot(&st.zones, st.slot);
    match temp {
        Some(t) => {
            st.temp = t;
            st.temp_valid = true;
            st.last_temp_ok = Some(Instant::now());
        }
        None => st.temp_valid = false,
    }
    let stale = st
        .last_temp_ok
        .map(|i| i.elapsed().as_millis() > TEMP_STALE_MS)
        .unwrap_or(true);

    if st.mode == Mode::System {
        st.target = -1;
        st.note = "system".into();
        return;
    }

    st.note = if st.suspended {
        "suspended".into()
    } else if st.boost {
        "boost".into()
    } else if st.mode == Mode::Auto && !st.temp_valid && stale {
        "safe".into()
    } else {
        "ok".into()
    };

    let target = if st.suspended {
        0
    } else if st.boost {
        100
    } else {
        match st.mode {
            Mode::Manual => st.manual_pwm,
            Mode::Auto => {
                if st.temp_valid {
                    st.curve.pwm_at(st.temp as f32)
                } else if stale {
                    st.note = "safe".into();
                    SAFE_PWM
                } else {
                    return;
                }
            }
            Mode::System => return,
        }
    };
    st.target = target;

    let wanted = if st.mode == Mode::Auto && !st.suspended {
        slew(st.last_applied, target)
    } else {
        target
    };
    if st.last_applied != wanted {
        if let Some(fan) = &st.fan {
            match write_pwm(&fan.pwm, wanted) {
                Ok(actual) => {
                    st.last_applied = actual;
                    st.pwm = actual;
                }
                Err(_) => st.note = "write_failed".into(),
            }
        }
    }
}

fn poll_loop(state: Arc<Mutex<State>>) {
    loop {
        let interval;
        let mut release = false;
        {
            let mut st = state.lock().unwrap();
            if !st.running {
                break;
            }
            // 空闲后不再退出进程。退出会迫使应用下次启动再拉一次 su，
            // 也就是再走一遍授权路径；这里只把风扇交还系统并继续监听，
            // 客户端重连后 MODE 会重新接管。
            if st.last_client.elapsed().as_millis() > IDLE_RELEASE_MS && st.mode != Mode::System {
                st.mode = Mode::System;
                st.target = -1;
                st.last_applied = -1;
                st.note = "idle_system".into();
                release = true;
            }
            interval = st.interval_ms;
            tick(&mut st);
        }
        if release {
            set_system_control(true);
        }
        thread::sleep(Duration::from_millis(interval.max(200)));
    }
}

fn status_line(st: &State) -> String {
    format!(
        "OK pwm={} temp={} tv={} slot={} mode={} target={} note={}",
        st.pwm,
        st.temp,
        if st.temp_valid { 1 } else { 0 },
        st.slot,
        st.mode.name(),
        st.target,
        st.note
    )
}

fn execute(cmd: &str, state: &Arc<Mutex<State>>) -> String {
    let mut parts = cmd.split_whitespace();
    let op = parts.next().unwrap_or("");
    match op {
        "STATUS" => {
            let st = state.lock().unwrap();
            status_line(&st)
        }
        "MODE" => {
            let mode = match parts.next().and_then(Mode::parse) {
                Some(m) => m,
                None => return "ERR mode".into(),
            };
            let mut st = state.lock().unwrap();
            let old = st.mode;
            st.mode = mode;
            if old == Mode::System && mode != Mode::System {
                set_system_control(false);
            } else if mode == Mode::System {
                set_system_control(true);
            }
            st.last_applied = -1;
            format!("OK mode={}", mode.name())
        }
        "PWM" => {
            let value = match parts.next().and_then(|v| v.parse::<i32>().ok()) {
                Some(v) => v.clamp(0, 100),
                None => return "ERR pwm".into(),
            };
            let mut st = state.lock().unwrap();
            st.manual_pwm = value;
            format!("OK pwm={}", value)
        }
        "SLOT" => {
            let slot = match parts.next().and_then(|v| v.parse::<usize>().ok()) {
                Some(v) if v < SLOT_COUNT => v,
                _ => return "ERR slot".into(),
            };
            let mut st = state.lock().unwrap();
            if st.zones[slot].is_empty() {
                return "ERR slot_empty".into();
            }
            st.slot = slot;
            st.last_applied = -1;
            format!("OK slot={}", slot)
        }
        "INTERVAL" => {
            let ms = match parts.next().and_then(|v| v.parse::<u64>().ok()) {
                Some(v) => v.clamp(500, 5000),
                None => return "ERR interval".into(),
            };
            let mut st = state.lock().unwrap();
            st.interval_ms = ms;
            format!("OK interval={}", ms)
        }
        "CURVE" => {
            let raw = parts.next().unwrap_or("");
            let curve = match Curve::parse(raw) {
                Ok(c) => c,
                Err(e) => return format!("ERR curve:{}", e.replace(' ', "_")),
            };
            let mut st = state.lock().unwrap();
            st.curve = curve;
            "OK curve".into()
        }
        "SUSPEND" => {
            let mut st = state.lock().unwrap();
            st.suspended = true;
            "OK suspended".into()
        }
        "RESUME" => {
            let mut st = state.lock().unwrap();
            st.suspended = false;
            "OK resumed".into()
        }
        "BOOST" => {
            let on = matches!(parts.next(), Some("on") | Some("1"));
            let mut st = state.lock().unwrap();
            st.boost = on;
            format!("OK boost={}", if on { "on" } else { "off" })
        }
        "STOP" => "OK stop".into(),
        _ => "ERR unknown".into(),
    }
}

fn handle_client(stream: UnixStream, state: Arc<Mutex<State>>) {
    let mut writer = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let reader = BufReader::new(stream);
    for line in reader.lines() {
        let line = match line {
            Ok(l) => l,
            Err(_) => break,
        };
        let cmd = line.trim();
        if cmd.is_empty() {
            continue;
        }
        if let Ok(mut st) = state.lock() {
            st.last_client = Instant::now();
        }
        let response = execute(cmd, &state);
        if writer.write_all(response.as_bytes()).is_err() || writer.write_all(b"\n").is_err() {
            break;
        }
        if cmd == "STOP" {
            let mode = {
                let st = state.lock().unwrap();
                st.mode
            };
            if mode != Mode::System {
                set_system_control(true);
            }
            thread::sleep(Duration::from_millis(100));
            std::process::exit(0);
        }
    }
}

fn main() {
    let mut name = String::new();
    let mut interval: u64 = 1000;
    let mut mode = Mode::Auto;
    let mut slot: usize = 0;
    let args: Vec<String> = std::env::args().collect();
    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--name" if i + 1 < args.len() => {
                name = args[i + 1].clone();
                i += 2;
            }
            "--interval" if i + 1 < args.len() => {
                interval = args[i + 1].parse().unwrap_or(1000).clamp(500, 5000);
                i += 2;
            }
            "--mode" if i + 1 < args.len() => {
                mode = Mode::parse(&args[i + 1]).unwrap_or(Mode::Auto);
                i += 2;
            }
            "--slot" if i + 1 < args.len() => {
                slot = args[i + 1].parse().unwrap_or(0).min(SLOT_COUNT - 1);
                i += 2;
            }
            _ => i += 1,
        }
    }
    if name.is_empty() {
        eprintln!("missing --name");
        std::process::exit(2);
    }

    let fan = match find_fan() {
        Some(f) => f,
        None => {
            eprintln!("no fan node");
            std::process::exit(3);
        }
    };
    let zones = discover_zones();
    if zones[slot].is_empty() {
        // Fall back to CPU slot rather than polling a dead sensor.
        if !zones[0].is_empty() {
            slot = 0;
        }
    }

    let addr = match SocketAddr::from_abstract_name(name.as_bytes()) {
        Ok(a) => a,
        Err(e) => {
            eprintln!("addr: {}", e);
            std::process::exit(4);
        }
    };
    let listener = match UnixListener::bind_addr(&addr) {
        Ok(l) => l,
        Err(e) => {
            eprintln!("bind: {}", e);
            std::process::exit(5);
        }
    };

    if mode != Mode::System {
        set_system_control(false);
    }

    let state = Arc::new(Mutex::new(State {
        mode,
        manual_pwm: 51,
        boost: false,
        suspended: false,
        slot,
        interval_ms: interval,
        curve: Curve::default_curve(),
        pwm: -1,
        temp: 0,
        temp_valid: false,
        last_temp_ok: None,
        target: -1,
        last_applied: -1,
        note: "init".into(),
        running: true,
        last_client: Instant::now(),
        fan: Some(fan),
        zones,
    }));

    let poll_state = state.clone();
    thread::spawn(move || poll_loop(poll_state));

    for stream in listener.incoming() {
        match stream {
            Ok(s) => {
                let client_state = state.clone();
                thread::spawn(move || handle_client(s, client_state));
            }
            Err(_) => break,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn curve_interpolates() {
        let c = Curve::parse("40,20;60,80").unwrap();
        assert_eq!(c.pwm_at(40.0), 20);
        assert_eq!(c.pwm_at(50.0), 50);
        assert_eq!(c.pwm_at(60.0), 80);
        assert_eq!(c.pwm_at(10.0), 20);
        assert_eq!(c.pwm_at(90.0), 80);
    }

    #[test]
    fn curve_rejects_decreasing() {
        assert!(Curve::parse("40,80;50,40").is_err());
        assert!(Curve::parse("40,20;40,30").is_err());
        assert!(Curve::parse("30,0").is_err());
    }

    #[test]
    fn curve_sorts_input() {
        let c = Curve::parse("60,80;40,20;50,50").unwrap();
        assert_eq!(c.pwm_at(40.0), 20);
    }

    #[test]
    fn slew_steps() {
        assert_eq!(slew(-1, 50), 50);
        assert_eq!(slew(10, 100), 18);
        assert_eq!(slew(95, 100), 100);
    }
}
