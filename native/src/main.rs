//! fanctld — root fan controller daemon.
//!
//! Polls thermal zones and the fan PWM node directly (no shell), evaluates the
//! temperature→PWM curve, writes duty, and serves the Android app over an
//! abstract Unix socket. The app is a client: it sends config and reads status.
//!
//! Protocol v3: VERSION/STATE/HISTORY/EVENTS commands, milli-degree sampling,
//! a per-slot profile sample, an in-memory history ring and an event log.
//! The daemon outlives the app, so it is the only component that can record
//! what happens while no client is connected.

use std::collections::VecDeque;
use std::fs;
use std::io::{BufRead, BufReader, Write};
#[cfg(target_os = "android")]
use std::os::android::net::SocketAddrExt;
use std::os::fd::AsRawFd;
#[cfg(target_os = "linux")]
use std::os::linux::net::SocketAddrExt;
use std::os::unix::net::{SocketAddr, UnixListener, UnixStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime};

/// Linux SO_PEERCRED via raw syscalls — std has no credential API and the
/// daemon stays dependency-free. On Android every local app can reach the
/// abstract socket, so the uid check is the only auth boundary.
const SOL_SOCKET: i32 = 1;
const SO_PEERCRED: i32 = 17;

#[repr(C)]
struct Ucred {
    pid: i32,
    uid: u32,
    gid: u32,
}

extern "C" {
    fn getsockopt(
        fd: i32,
        level: i32,
        name: i32,
        value: *mut core::ffi::c_void,
        len: *mut u32,
    ) -> i32;
}

/// Peer uid of a connected unix socket. None when the syscall fails.
fn peer_uid(stream: &UnixStream) -> Option<u32> {
    let mut cred = Ucred {
        pid: 0,
        uid: u32::MAX,
        gid: 0,
    };
    let mut len = core::mem::size_of::<Ucred>() as u32;
    let rc = unsafe {
        getsockopt(
            stream.as_raw_fd(),
            SOL_SOCKET,
            SO_PEERCRED,
            &mut cred as *mut Ucred as *mut core::ffi::c_void,
            &mut len,
        )
    };
    if rc != 0 || len < core::mem::size_of::<Ucred>() as u32 {
        return None;
    }
    Some(cred.uid)
}

/// Only the owning app, root and shell may drive the fan. Anything else on
/// the device can open an abstract socket name; without this check any app
/// could STOP the daemon or force PWM to 100.
/// `app_uid` comes from --app-uid: the daemon itself runs as root, so
/// comparing against getuid() would lock the real client out.
fn uid_allowed(uid: u32, app_uid: u32) -> bool {
    uid == app_uid || uid == 0 || uid == 2000
}

/// Wire protocol version. The client checks VERSION after connect and
/// respawns a stale daemon on mismatch.
mod ownership;
use ownership::{Control, Owner};

const PROTOCOL: u32 = 4;

const SAFE_PWM: i32 = 80;
/// Consecutive failed temp reads before SAFE_PWM kicks in (was: first failure).
const SAFE_STREAK: u32 = 3;
const MAX_STEP: i32 = 8;
const TEMP_STALE_MS: u128 = 10_000;
const IDLE_RELEASE_MS: u128 = 300_000;
const SLOT_COUNT: usize = 8;
/// History ring capacity: 2h at the default 1 record/s; at INTERVAL <1000ms
/// rec_div stays 1, so records arrive faster and the window shrinks.
const RING_CAP: usize = 7_200;
const EVENT_CAP: usize = 128;
const MAX_CLIENTS: usize = 16;
const CLIENT_READ_TIMEOUT: Duration = Duration::from_secs(30);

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

#[derive(Clone, Copy, PartialEq, Debug)]
enum Note {
    Init,
    Ok,
    Safe,
    Boost,
    Suspended,
    IdleSystem,
    System,
    Fallback,
    WriteFailed,
}

impl Note {
    fn name(self) -> &'static str {
        match self {
            Note::Init => "init",
            Note::Ok => "ok",
            Note::Safe => "safe",
            Note::Boost => "boost",
            Note::Suspended => "suspended",
            Note::IdleSystem => "idle_system",
            Note::System => "system",
            Note::Fallback => "fallback",
            Note::WriteFailed => "write_failed",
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
                (37.0, 0.0),
                (38.0, 30.0),
                (42.0, 45.0),
                (48.0, 70.0),
                (54.0, 86.0),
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

/// One history record. profile holds per-slot milli-degree temps, -1 = invalid.
#[derive(Clone, Copy)]
struct Record {
    t_ms: u64,
    temp_milli: i32,
    pwm: i32,
    profile: [i32; SLOT_COUNT],
    note: Note,
}

struct Event {
    t_ms: u64,
    kind: &'static str,
    detail: String,
}

struct State {
    mode: Mode,
    owner: Owner,
    release_retry_at: Option<Instant>,
    build_id: String,
    born: u128,
    manual_pwm: i32,
    boost: bool,
    suspended: bool,
    slot: usize,
    interval_ms: u64,
    curve: Curve,
    pwm: i32,
    /// Whole-°C view of temp_milli, kept for STATUS backwards compatibility.
    temp: i32,
    temp_milli: i32,
    temp_valid: bool,
    fail_streak: u32,
    /// Safe-state event dedup latch. Compared instead of `note`, which the
    /// WriteFailed overlay clobbers and would re-trigger the event every tick.
    safe_latched: bool,
    last_temp_ok: Option<Instant>,
    target: i32,
    initial_pwm: bool,
    note: Note,
    running: bool,
    lease_renewed: Instant,
    fan: Option<Fan>,
    zones: Vec<Vec<String>>,
    ring: VecDeque<Record>,
    events: VecDeque<Event>,
    started: Instant,
    /// Ticks per history record: decouples record rate from control rate.
    rec_div: u64,
    tick_no: u64,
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
    found.sort_by_key(|p| {
        if p.to_string_lossy().contains("odm:") {
            0
        } else {
            1
        }
    });
    found.first().map(|p| Fan {
        pwm: p.join("pwm_duty"),
    })
}

/// Milli-degree read. The kernel node reports milli-°C; keep full resolution
/// here and only truncate for the legacy STATUS `temp=` field.
fn read_zone(zone: &str) -> Option<i32> {
    let raw = fs::read_to_string(format!("/sys/class/thermal/{}/temp", zone)).ok()?;
    let milli: i64 = raw.trim().parse().ok()?;
    if !(1_000..=200_000).contains(&milli) {
        return None;
    }
    Some(milli as i32)
}

/// Max milli-degree temp per slot in one pass. -1 = no valid zone in slot.
fn sample_profile(zones: &[Vec<String>]) -> [i32; SLOT_COUNT] {
    let mut profile = [-1i32; SLOT_COUNT];
    for (i, list) in zones.iter().enumerate() {
        let mut max: Option<i32> = None;
        for zone in list {
            if let Some(t) = read_zone(zone) {
                max = Some(max.map_or(t, |m: i32| m.max(t)));
            }
        }
        profile[i] = max.unwrap_or(-1);
    }
    profile
}

fn read_pwm(path: &Path) -> Result<i32, String> {
    let value = fs::read_to_string(path)
        .map_err(|e| e.to_string())?
        .trim()
        .parse::<i32>()
        .map_err(|e| e.to_string())?;
    if (0..=100).contains(&value) {
        Ok(value)
    } else {
        Err("out of range PWM".into())
    }
}

fn write_pwm(path: &Path, value: i32) -> Result<i32, String> {
    // Don't create missing driver nodes; read back the value after every write.
    fs::OpenOptions::new()
        .write(true)
        .truncate(true)
        .open(path)
        .and_then(|mut f| writeln!(f, "{value}"))
        .map_err(|e| e.to_string())?;
    read_pwm(path)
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

fn ms_since(start: &Instant) -> u64 {
    start.elapsed().as_millis() as u64
}

fn push_event(st: &mut State, kind: &'static str, detail: String) {
    if st.events.len() == EVENT_CAP {
        st.events.pop_front();
    }
    st.events.push_back(Event {
        t_ms: ms_since(&st.started),
        kind,
        detail,
    });
}

fn record_sample(st: &mut State, profile: &[i32; SLOT_COUNT]) {
    if st.tick_no % st.rec_div != 0 {
        return;
    }
    if st.ring.len() == RING_CAP {
        st.ring.pop_front();
    }
    st.ring.push_back(Record {
        t_ms: ms_since(&st.started),
        temp_milli: if st.temp_valid { st.temp_milli } else { -1 },
        pwm: st.pwm,
        profile: *profile,
        note: st.note,
    });
}

fn tick(st: &mut State, profile: &[i32; SLOT_COUNT]) {
    st.tick_no = st.tick_no.wrapping_add(1);
    let slot_milli = profile.get(st.slot).copied().unwrap_or(-1);
    // 控制输入优先选中槽；选中槽失效时回退到全槽最大值，只有整个
    // 热感 picture 都丢了才走 SAFE——避免"CPU 区读失败但电池 70°C
    // 时按 SAFE_PWM=80 裸跑"的盲区。
    let fallback = profile
        .iter()
        .copied()
        .filter(|v| *v >= 0)
        .max()
        .unwrap_or(-1);
    let milli = if slot_milli >= 0 {
        slot_milli
    } else {
        fallback
    };
    let using_fallback = slot_milli < 0 && milli >= 0;
    if milli >= 0 {
        st.temp_milli = milli;
        st.temp = (milli / 1000) as i32;
        st.temp_valid = true;
        st.fail_streak = 0;
        st.last_temp_ok = Some(Instant::now());
    } else {
        st.temp_valid = false;
        st.fail_streak = st.fail_streak.saturating_add(1);
    }
    let stale = st
        .last_temp_ok
        .map(|i| i.elapsed().as_millis() > TEMP_STALE_MS)
        .unwrap_or(true);

    if let Some(fan) = &st.fan {
        st.pwm = read_pwm(&fan.pwm).unwrap_or(-1);
    }
    if st.owner != Owner::Daemon {
        st.target = -1;
        return;
    }

    let safe_due =
        st.mode == Mode::Auto && !st.temp_valid && stale && st.fail_streak >= SAFE_STREAK;
    if safe_due && !st.safe_latched {
        push_event(
            st,
            "safe",
            format!("slot={} streak={}", st.slot, st.fail_streak),
        );
    }
    st.safe_latched = safe_due;

    st.note = if st.suspended {
        Note::Suspended
    } else if st.boost {
        Note::Boost
    } else if using_fallback {
        Note::Fallback
    } else if safe_due {
        Note::Safe
    } else {
        Note::Ok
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
                    st.curve.pwm_at(st.temp_milli as f32 / 1000.0)
                } else if safe_due {
                    SAFE_PWM
                } else {
                    // 冷启动宽限或短暂读失败：保持现状，不写，也不进 SAFE。
                    return;
                }
            }
            Mode::System => return,
        }
    };
    st.target = target;

    let wanted = if st.mode == Mode::Auto && !st.suspended && !st.initial_pwm {
        slew(st.pwm, target)
    } else {
        target
    };
    if st.pwm != wanted {
        if let Some(fan) = &st.fan {
            match write_pwm(&fan.pwm, wanted) {
                Ok(actual) => {
                    st.pwm = actual;
                    st.initial_pwm = false;
                }
                Err(_) => {
                    st.pwm = read_pwm(&fan.pwm).unwrap_or(-1);
                    if st.note != Note::WriteFailed {
                        push_event(st, "write_failed", format!("target={}", wanted));
                    }
                    st.note = Note::WriteFailed;
                }
            }
        }
    } else {
        st.initial_pwm = false;
    }
}

fn poll_loop(state: Arc<Mutex<State>>, control: Arc<Control>) {
    loop {
        let zones = {
            let st = state.lock().unwrap();
            if !st.running {
                break;
            }
            st.zones.clone()
        };
        let profile = sample_profile(&zones);
        let interval;
        {
            let _gate = control.gate.lock().unwrap();
            let (expired, retry) = {
                let st = state.lock().unwrap();
                if !st.running {
                    break;
                }
                (
                    st.owner == Owner::Daemon
                        && st.lease_renewed.elapsed().as_millis() > IDLE_RELEASE_MS,
                    st.release_retry_at.is_some_and(|t| Instant::now() >= t),
                )
            };
            if expired || retry {
                control.release(&state, expired);
            }
            let mut st = state.lock().unwrap();
            interval = st.interval_ms;
            tick(&mut st, &profile);
            record_sample(&mut st, &profile);
        }
        thread::sleep(Duration::from_millis(interval.max(200)));
    }
}

fn status_line(st: &State) -> String {
    format!(
        "OK pwm={} pv={} temp={} tm={} tv={} slot={} mode={} target={} owner={} note={}",
        st.pwm,
        i32::from(st.pwm >= 0),
        st.temp,
        if st.temp_valid { st.temp_milli } else { -1 },
        if st.temp_valid { 1 } else { 0 },
        st.slot,
        st.mode.name(),
        st.target,
        st.owner.name(),
        match st.owner {
            Owner::TakingOver | Owner::ReleasePending => st.owner.name(),
            _ => st.note.name(),
        }
    )
}

fn format_record(r: &Record) -> String {
    format!(
        "t={} tm={} pwm={} note={} p={}",
        r.t_ms,
        r.temp_milli,
        r.pwm,
        r.note.name(),
        r.profile
            .iter()
            .map(|v| v.to_string())
            .collect::<Vec<_>>()
            .join("|")
    )
}

fn format_event(e: &Event) -> String {
    format!("t={} ev={} d={}", e.t_ms, e.kind, e.detail)
}

fn execute(cmd: &str, state: &Arc<Mutex<State>>, control: &Control) -> Vec<String> {
    let mut parts = cmd.split_whitespace();
    let op = parts.next().unwrap_or("");
    let read_only = matches!(op, "STATUS" | "STATE" | "VERSION" | "HISTORY" | "EVENTS");
    let _gate = (!read_only).then(|| control.gate.lock().unwrap());
    if !state.lock().unwrap().running {
        return vec!["ERR stopped".into()];
    }
    match op {
        "STATUS" => {
            let st = state.lock().unwrap();
            vec![status_line(&st)]
        }
        "VERSION" => {
            let st = state.lock().unwrap();
            vec![format!(
                "OK proto={} name=fanctld build={} pid={} born={}",
                PROTOCOL,
                st.build_id,
                std::process::id(),
                st.born
            )]
        }
        "STATE" => {
            let st = state.lock().unwrap();
            vec![format!(
                "OK mode={} manual={} boost={} susp={} slot={} interval={} curve_len={} target={} pwm={}",
                st.mode.name(),
                st.manual_pwm,
                st.boost as i32,
                st.suspended as i32,
                st.slot,
                st.interval_ms,
                st.curve.pts.len(),
                st.target,
                st.pwm
            )]
        }
        "MODE" => {
            let Some(mode) = parts.next().and_then(Mode::parse) else {
                return vec!["ERR mode".into()];
            };
            let manual = match parts.next() {
                None => None,
                Some(arg) if mode == Mode::Manual && parts.next().is_none() => {
                    match arg.parse::<i32>() {
                        Ok(v) if (0..=100).contains(&v) => Some(v),
                        _ => return vec!["ERR pwm".into()],
                    }
                }
                _ => return vec!["ERR mode".into()],
            };
            if mode == Mode::System {
                if !control.release(state, false) {
                    return vec!["ERR handover_release".into()];
                }
            } else if !control.take(state, mode, manual) {
                return vec!["ERR handover_takeover".into()];
            }
            vec![format!("OK mode={}", mode.name())]
        }
        "RENEW" => {
            let mut st = state.lock().unwrap();
            if st.owner != Owner::Daemon || st.lease_renewed.elapsed().as_millis() > IDLE_RELEASE_MS
            {
                return vec!["ERR no_control_lease".into()];
            }
            st.lease_renewed = Instant::now();
            vec!["OK renewed".into()]
        }
        "PWM" => {
            let value = match parts.next().and_then(|v| v.parse::<i32>().ok()) {
                Some(v) => v.clamp(0, 100),
                None => return vec!["ERR pwm".into()],
            };
            let mut st = state.lock().unwrap();
            st.manual_pwm = value;
            vec![format!("OK pwm={}", value)]
        }
        "SLOT" => {
            let slot = match parts.next().and_then(|v| v.parse::<usize>().ok()) {
                Some(v) if v < SLOT_COUNT => v,
                _ => return vec!["ERR slot".into()],
            };
            let mut st = state.lock().unwrap();
            if st.zones[slot].is_empty() {
                return vec!["ERR slot_empty".into()];
            }
            st.slot = slot;
            st.initial_pwm = true;
            vec![format!("OK slot={}", slot)]
        }
        "INTERVAL" => {
            let ms = match parts.next().and_then(|v| v.parse::<u64>().ok()) {
                Some(v) => v.clamp(500, 5000),
                None => return vec!["ERR interval".into()],
            };
            let mut st = state.lock().unwrap();
            st.interval_ms = ms;
            st.rec_div = (ms / 1000).max(1);
            vec![format!("OK interval={}", ms)]
        }
        "CURVE" => {
            let raw = parts.next().unwrap_or("");
            let curve = match Curve::parse(raw) {
                Ok(c) => c,
                Err(e) => return vec![format!("ERR curve:{}", e.replace(' ', "_"))],
            };
            let mut st = state.lock().unwrap();
            st.curve = curve;
            vec!["OK curve".into()]
        }
        "SUSPEND" => {
            let mut st = state.lock().unwrap();
            if !st.suspended {
                push_event(&mut st, "suspend", String::new());
            }
            st.suspended = true;
            vec!["OK suspended".into()]
        }
        "RESUME" => {
            let mut st = state.lock().unwrap();
            if st.suspended {
                push_event(&mut st, "resume", String::new());
            }
            st.suspended = false;
            vec!["OK resumed".into()]
        }
        "BOOST" => {
            let on = match parts.next() {
                Some("on") | Some("1") => true,
                Some("off") | Some("0") => false,
                _ => return vec!["ERR boost".into()],
            };
            let mut st = state.lock().unwrap();
            if st.boost != on {
                push_event(&mut st, "boost", if on { "on" } else { "off" }.into());
            }
            st.boost = on;
            vec![format!("OK boost={}", if on { "on" } else { "off" })]
        }
        "HISTORY" => {
            let n = parts
                .next()
                .and_then(|v| v.parse::<usize>().ok())
                .unwrap_or(600)
                .clamp(1, RING_CAP);
            let st = state.lock().unwrap();
            let skip = st.ring.len().saturating_sub(n);
            let mut out = vec![format!("OK count={}", st.ring.len() - skip)];
            out.extend(st.ring.iter().skip(skip).map(format_record));
            out
        }
        "EVENTS" => {
            let n = parts
                .next()
                .and_then(|v| v.parse::<usize>().ok())
                .unwrap_or(EVENT_CAP)
                .clamp(1, EVENT_CAP);
            let st = state.lock().unwrap();
            let skip = st.events.len().saturating_sub(n);
            let mut out = vec![format!("OK count={}", st.events.len() - skip)];
            out.extend(st.events.iter().skip(skip).map(format_event));
            out
        }
        "STOP" if parts.next().is_none() => {
            if !control.release(state, false) {
                return vec!["ERR handover_release".into()];
            }
            state.lock().unwrap().running = false;
            vec!["OK stop".into()]
        }
        _ => vec!["ERR unknown".into()],
    }
}

fn handle_client(stream: UnixStream, state: Arc<Mutex<State>>, control: Arc<Control>) {
    let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));
    let _ = stream.set_read_timeout(Some(CLIENT_READ_TIMEOUT));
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
        let response = execute(cmd, &state, &control);
        let stop = response.first().is_some_and(|l| l == "OK stop");
        let mut broken = false;
        for out in &response {
            if writer.write_all(out.as_bytes()).is_err() || writer.write_all(b"\n").is_err() {
                broken = true;
                break;
            }
        }
        // An acknowledged release cannot be undone even if the requester left.
        if stop {
            std::process::exit(0);
        }
        if broken {
            break;
        }
    }
}

fn abstract_addr(name: &[u8]) -> std::io::Result<SocketAddr> {
    SocketAddr::from_abstract_name(name)
}

pub(crate) fn bind_abstract_with_retry(addr: &SocketAddr) -> std::io::Result<UnixListener> {
    let mut attempts = 0;
    loop {
        match UnixListener::bind_addr(addr) {
            Ok(l) => return Ok(l),
            Err(e) => {
                attempts += 1;
                if attempts > 30 {
                    return Err(e);
                }
                thread::sleep(Duration::from_millis(100));
            }
        }
    }
}

fn main() {
    let mut name = String::new();
    let mut interval: u64 = 1000;
    let mut mode = Mode::System;
    let mut build_id = "dev".to_string();
    let mut super_mode = false;
    let mut guarded = false;
    let mut slot: usize = 0;
    let mut app_uid: u32 = 0;
    let mut fan_path: Option<PathBuf> = None;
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
            "--build-id" if i + 1 < args.len() => {
                let id = &args[i + 1];
                if id.len() != 64 || !id.bytes().all(|b| b.is_ascii_hexdigit()) {
                    eprintln!("invalid build id");
                    std::process::exit(2);
                }
                build_id = id.to_owned();
                i += 2;
            }
            "--supervise" => {
                super_mode = true;
                i += 1;
            }
            "--guarded-worker" => {
                guarded = true;
                i += 1;
            }
            // 测试/调试：跳过 :xiaomi_fan 发现直接用给定 pwm 节点。
            "--fan-path" if i + 1 < args.len() => {
                fan_path = Some(PathBuf::from(args[i + 1].clone()));
                i += 2;
            }
            // 唯一被授权控制风扇的应用 uid（Java 侧传 Process.myUid()）。
            // 不传时退回 0：只允许 root/shell，适合纯调试场景。
            "--app-uid" if i + 1 < args.len() => {
                app_uid = args[i + 1].parse().unwrap_or(0);
                i += 2;
            }
            _ => i += 1,
        }
    }
    if name.is_empty() {
        eprintln!("missing --name");
        std::process::exit(2);
    }

    if super_mode {
        match ownership::supervise(&name, &args) {
            Ok(code) => std::process::exit(code),
            Err(e) => {
                eprintln!("supervisor: {e}");
                std::process::exit(5);
            }
        }
    }
    let control = match Control::new(guarded) {
        Ok(c) => Arc::new(c),
        Err(e) => {
            eprintln!("guard channel: {e}");
            std::process::exit(5);
        }
    };
    let fan = match fan_path {
        Some(p) => Some(Fan { pwm: p }),
        None => find_fan(),
    };
    let fan = match fan {
        Some(f) => f,
        None => {
            eprintln!("no fan node matching :xiaomi_fan under /sys/devices/platform");
            std::process::exit(3);
        }
    };
    let zones = discover_zones();
    if zones[slot].is_empty() {
        // 扫描全部 slot 找第一个非空的，而不是只回退 slot 0。
        if let Some(fallback) = zones.iter().position(|z| !z.is_empty()) {
            slot = fallback;
        }
    }

    let addr = match abstract_addr(name.as_bytes()) {
        Ok(a) => a,
        Err(e) => {
            eprintln!("addr: {}", e);
            std::process::exit(4);
        }
    };
    // 新旧 daemon 交接窗口：旧的刚收到 STOP 还有 100ms 退场时间，
    // abstract 名字未释放时 bind 会失败；重试 3s 再放弃。
    let listener = match bind_abstract_with_retry(&addr) {
        Ok(l) => l,
        Err(e) => {
            eprintln!("bind: {}", e);
            std::process::exit(5);
        }
    };

    let owner = if ownership::read_system_control() == Some(1) {
        Owner::System
    } else {
        Owner::Unverified
    };
    let state = Arc::new(Mutex::new(State {
        mode: Mode::System,
        owner,
        release_retry_at: None,
        build_id,
        born: SystemTime::now()
            .duration_since(SystemTime::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos(),
        manual_pwm: 51,
        boost: false,
        suspended: false,
        slot,
        interval_ms: interval,
        curve: Curve::default_curve(),
        pwm: -1,
        temp: 0,
        temp_milli: -1,
        temp_valid: false,
        fail_streak: 0,
        safe_latched: false,
        last_temp_ok: None,
        target: -1,
        initial_pwm: true,
        note: Note::Init,
        running: true,
        lease_renewed: Instant::now(),
        fan: Some(fan),
        zones,
        ring: VecDeque::with_capacity(64),
        events: VecDeque::with_capacity(16),
        started: Instant::now(),
        rec_div: (interval / 1000).max(1),
        tick_no: 0,
    }));
    push_event(&mut state.lock().unwrap(), "start", String::new());

    if mode != Mode::System {
        let _gate = control.gate.lock().unwrap();
        control.take(&state, mode, None);
    }
    let poll_state = state.clone();
    let poll_control = control.clone();
    thread::spawn(move || poll_loop(poll_state, poll_control));

    let active_clients = Arc::new(AtomicUsize::new(0));
    for stream in listener.incoming() {
        match stream {
            Ok(s) => match peer_uid(&s) {
                Some(uid) if uid_allowed(uid, app_uid) => {
                    if active_clients.load(Ordering::Acquire) >= MAX_CLIENTS {
                        eprintln!("too many active clients, rejecting uid {uid}");
                        continue;
                    }
                    active_clients.fetch_add(1, Ordering::AcqRel);
                    let client_state = state.clone();
                    let client_control = control.clone();
                    let counter = active_clients.clone();
                    thread::spawn(move || {
                        handle_client(s, client_state, client_control);
                        counter.fetch_sub(1, Ordering::AcqRel);
                    });
                }
                other => {
                    eprintln!("client uid {:?} rejected", other);
                }
            },
            Err(_) => break,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_state() -> State {
        State {
            mode: Mode::Auto,
            owner: Owner::Daemon,
            release_retry_at: None,
            build_id: "test".into(),
            born: 0,
            manual_pwm: 51,
            boost: false,
            suspended: false,
            slot: 0,
            interval_ms: 1000,
            curve: Curve::default_curve(),
            pwm: -1,
            temp: 0,
            temp_milli: -1,
            temp_valid: false,
            fail_streak: 0,
            safe_latched: false,
            last_temp_ok: None,
            target: -1,
            initial_pwm: true,
            note: Note::Init,
            running: true,
            lease_renewed: Instant::now(),
            fan: None,
            zones: vec![Vec::new(); SLOT_COUNT],
            ring: VecDeque::new(),
            events: VecDeque::new(),
            started: Instant::now(),
            rec_div: 1,
            tick_no: 0,
        }
    }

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

    #[test]
    fn curve_uses_milli_resolution() {
        // 92.766°C 必须落在曲线高端，而不是被整除成 92 后才插值。
        let c = Curve::parse("40,20;60,80").unwrap();
        assert_eq!(c.pwm_at(92_766f32 / 1000.0), 80);
        let c2 = Curve::parse("40,0;50,100").unwrap();
        assert_eq!(c2.pwm_at(45_500f32 / 1000.0), 55);
    }

    #[test]
    fn safe_pwm_requires_streak() {
        let mut st = test_state();
        let empty = [-1i32; SLOT_COUNT];
        // 前两次失败：宽限，不写 SAFE。
        tick(&mut st, &empty);
        tick(&mut st, &empty);
        assert_eq!(st.note, Note::Ok);
        assert_eq!(st.target, -1);
        // 第三次连续失败：SAFE_PWM。
        tick(&mut st, &empty);
        assert_eq!(st.note, Note::Safe);
        assert_eq!(st.target, SAFE_PWM);
        // 持续失败 + 写失败覆盖 note 也不能让 safe 事件重复入环。
        for _ in 0..10 {
            tick(&mut st, &empty);
        }
        assert_eq!(st.events.iter().filter(|e| e.kind == "safe").count(), 1);
        // 恢复读取后清除。
        let mut good = [-1i32; SLOT_COUNT];
        good[0] = 45_500;
        tick(&mut st, &good);
        assert_eq!(st.note, Note::Ok);
        assert_eq!(st.fail_streak, 0);
    }

    #[test]
    fn fallback_uses_valid_slot_then_safe() {
        let mut st = test_state();
        // 选中槽（0，CPU）失效、电池槽有效：按电池温度控制，note=fallback，不进 SAFE。
        let mut p = [-1i32; SLOT_COUNT];
        p[3] = 50_000;
        tick(&mut st, &p);
        assert!(st.temp_valid);
        assert_eq!(st.temp_milli, 50_000);
        assert_eq!(st.note, Note::Fallback);
        assert_eq!(st.fail_streak, 0);
        // 全槽失效：回退消失；先把 last_temp_ok 做旧越过 10s stale 窗口，
        // 连续失败后按 SAFE 流程走。
        st.last_temp_ok = Some(Instant::now() - Duration::from_millis(TEMP_STALE_MS as u64 + 500));
        let empty = [-1i32; SLOT_COUNT];
        for _ in 0..3 {
            tick(&mut st, &empty);
        }
        assert_eq!(st.note, Note::Safe);
        // 选中槽恢复：立即回到正常控制。
        let mut good = [-1i32; SLOT_COUNT];
        good[0] = 45_500;
        tick(&mut st, &good);
        assert_eq!(st.note, Note::Ok);
        assert_eq!(st.temp_milli, 45_500);
    }

    #[test]
    fn peer_cred_of_socketpair_is_own_uid() {
        let (a, _b) = UnixStream::pair().unwrap();
        let uid = peer_uid(&a).expect("SO_PEERCRED on socketpair");
        // socketpair 两端同进程同 uid；uid_allowed 的判定矩阵：
        assert!(uid_allowed(uid, uid)); // 本应用
        assert!(uid_allowed(0, uid)); // root
        assert!(uid_allowed(2000, uid)); // shell
        assert!(!uid_allowed(uid + 1, uid)); // 其它 app
        assert!(!uid_allowed(1000, uid));
    }

    #[test]
    fn ring_decimates_and_caps() {
        let mut st = test_state();
        st.rec_div = 3;
        let empty = [-1i32; SLOT_COUNT];
        for _ in 0..20 {
            tick(&mut st, &empty);
            record_sample(&mut st, &empty);
        }
        assert_eq!(st.ring.len(), 20 / 3); // ticks 3,6,9,12,15,18 → 6 records
        st.rec_div = 1;
        for _ in 0..(RING_CAP + 10) {
            record_sample(&mut st, &empty);
        }
        assert_eq!(st.ring.len(), RING_CAP);
    }

    #[test]
    fn events_cap_at_limit() {
        let mut st = test_state();
        for i in 0..(EVENT_CAP + 25) {
            push_event(&mut st, "test", format!("{}", i));
        }
        assert_eq!(st.events.len(), EVENT_CAP);
        assert_eq!(st.events.front().unwrap().detail, "25");
    }

    #[test]
    fn record_and_event_lines() {
        let r = Record {
            t_ms: 1234,
            temp_milli: 45_500,
            pwm: 55,
            profile: [45_500, -1, 40_000, -1, -1, -1, -1, -1],
            note: Note::Ok,
        };
        let line = format_record(&r);
        assert!(line.starts_with("t=1234 tm=45500 pwm=55 note=ok p="));
        assert!(line.contains("45500|-1|40000"));
        let e = Event {
            t_ms: 99,
            kind: "safe",
            detail: "slot=0 streak=3".into(),
        };
        assert_eq!(format_event(&e), "t=99 ev=safe d=slot=0 streak=3");
    }

    #[test]
    fn execute_state_and_boost() {
        let control = Control::new(false).unwrap();
        let st = Arc::new(Mutex::new(test_state()));
        assert_eq!(
            execute("STATE", &st, &control)[0],
            "OK mode=auto manual=51 boost=0 susp=0 slot=0 interval=1000 curve_len=7 target=-1 pwm=-1"
        );
        // 非法 token 必须拒绝，不能静默当 off。
        assert_eq!(execute("BOOST maybe", &st, &control)[0], "ERR boost");
        assert_eq!(execute("BOOST on", &st, &control)[0], "OK boost=on");
        assert!(execute("STATE", &st, &control)[0].contains("boost=1"));
        assert_eq!(execute("BOOST off", &st, &control)[0], "OK boost=off");
        assert!(execute("VERSION", &st, &control)[0]
            .starts_with("OK proto=4 name=fanctld build=test pid="));
    }

    #[test]
    fn expired_lease_cannot_be_resurrected_by_renew() {
        let control = Control::new(false).unwrap();
        let st = Arc::new(Mutex::new(test_state()));
        assert_eq!(execute("RENEW", &st, &control)[0], "OK renewed");
        st.lock().unwrap().lease_renewed = Instant::now() - Duration::from_secs(310);
        assert_eq!(execute("RENEW", &st, &control)[0], "ERR no_control_lease");
    }
}
