//! Serialize the paths that change OEM ownership and keep recovery outside the worker.
use super::{push_event, Mode, Note, State};
use std::io::{self, Read, Write};
use std::os::fd::{AsFd, AsRawFd, OwnedFd};
use std::os::unix::net::UnixStream;
use std::process::{Command, Stdio};
use std::sync::Mutex;
use std::thread;
use std::time::{Duration, Instant};

const RELEASE_RETRY: Duration = Duration::from_secs(2);
const MAX_RESTORE_ATTEMPTS: u32 = 30;
const GUARD_READ_TIMEOUT: Duration = Duration::from_millis(12_000);
const SETTINGS_PUT_TIMEOUT: Duration = Duration::from_millis(10_000);
const SETTINGS_GET_TIMEOUT: Duration = Duration::from_millis(1_250);

#[derive(Clone, Copy, PartialEq, Debug)]
pub(super) enum Owner {
    Unverified,
    System,
    TakingOver,
    Daemon,
    ReleasePending,
}

impl Owner {
    pub(super) fn name(self) -> &'static str {
        match self {
            Self::Unverified => "unverified",
            Self::System => "system",
            Self::TakingOver => "taking_over",
            Self::Daemon => "daemon",
            Self::ReleasePending => "release_pending",
        }
    }
}

pub(super) struct Control {
    /// STATUS can still read the last snapshot during a slow Settings request.
    /// Every handover and PWM write, including idle release, takes this gate.
    pub(super) gate: Mutex<()>,
    guard: Option<UnixStream>,
}

impl Control {
    pub(super) fn new(guarded: bool) -> io::Result<Self> {
        let guard = if guarded {
            let fd = io::stdin().as_fd().try_clone_to_owned()?;
            let socket = UnixStream::from(fd);
            socket.peer_addr()?;
            socket.set_write_timeout(Some(Duration::from_millis(250)))?;
            socket.set_read_timeout(Some(GUARD_READ_TIMEOUT))?;
            Some(socket)
        } else {
            None
        };
        Ok(Self {
            gate: Mutex::new(()),
            guard,
        })
    }

    fn set_system(&self, enable: bool) -> bool {
        match self.guard.as_ref() {
            None => set_system_control(enable),
            Some(mut conn) => {
                let mut ack = [0];
                conn.write_all(&[if enable { b'R' } else { b'T' }]).is_ok()
                    && conn.read_exact(&mut ack).is_ok()
                    && ack[0] == b'1'
            }
        }
    }

    /// Caller holds `gate`. A failed release suspends PWM writes, retains its
    /// debt, and stays retryable; a failed takeover never grants write access.
    pub(super) fn release(&self, state: &Mutex<State>, idle: bool) -> bool {
        {
            let mut st = state.lock().unwrap();
            st.owner = Owner::ReleasePending;
            st.target = -1;
            st.boost = false;
            st.suspended = false;
        }
        let ok = self.set_system(true);
        let mut st = state.lock().unwrap();
        if ok {
            let changed = st.mode != Mode::System;
            st.mode = Mode::System;
            st.owner = Owner::System;
            st.release_retry_at = None;
            st.note = if idle { Note::IdleSystem } else { Note::System };
            if idle {
                push_event(&mut st, "idle_release", String::new());
            } else if changed {
                push_event(&mut st, "mode", "system".into());
            }
        } else {
            st.release_retry_at = Some(Instant::now() + RELEASE_RETRY);
            push_event(&mut st, "handover_fail", "release".into());
        }
        ok
    }

    /// Caller holds `gate`. Manual value and mode are published together.
    pub(super) fn take(&self, state: &Mutex<State>, mode: Mode, pwm: Option<i32>) -> bool {
        {
            let mut st = state.lock().unwrap();
            if st.owner == Owner::ReleasePending {
                return false;
            }
            st.owner = Owner::TakingOver;
            st.target = -1;
        }
        // Always verify: the OEM or another authorized actor may have changed
        // the setting since we last handed it off. The guardian arms repair
        // before the write and owns the Settings command even if we die.
        if !self.set_system(false) {
            {
                let mut st = state.lock().unwrap();
                push_event(&mut st, "handover_fail", "takeover".into());
            }
            self.release(state, false);
            return false;
        }
        let mut st = state.lock().unwrap();
        if let Some(value) = pwm {
            st.manual_pwm = value;
        }
        let changed = st.mode != mode;
        st.mode = mode;
        st.owner = Owner::Daemon;
        st.initial_pwm = true;
        st.lease_renewed = Instant::now();
        if changed {
            push_event(&mut st, "mode", mode.name().into());
        }
        true
    }
}

fn settings(args: &[&str], capture: bool) -> Option<Vec<u8>> {
    // Android's settings shell wrapper calls cmd. Invoke it directly so a
    // cancelled read can't leave an untracked wrapper child behind.
    let mut child = Command::new("/system/bin/cmd")
        .arg("settings")
        .args(args)
        .stdin(Stdio::null())
        // Binder shell commands transfer stderr as well; don't pass the
        // app-private log FD inherited from the su launcher.
        .stderr(Stdio::null())
        .stdout(if capture {
            Stdio::piped()
        } else {
            Stdio::null()
        })
        .spawn()
        .ok()?;
    let timeout = if capture {
        SETTINGS_GET_TIMEOUT
    } else {
        SETTINGS_PUT_TIMEOUT
    };
    let deadline = Instant::now() + timeout;
    loop {
        match child.try_wait() {
            Ok(Some(status)) if status.success() => break,
            Ok(Some(_)) => return None,
            Ok(None) if Instant::now() < deadline => thread::sleep(Duration::from_millis(20)),
            _ => {
                let _ = child.kill();
                thread::spawn(move || {
                    let _ = child.wait();
                });
                return None;
            }
        }
    }
    if !capture {
        return Some(Vec::new());
    }
    let mut reader = child.stdout.take()?;
    // Linux/Android fcntl on the local pipe: don't wait on a retained remote FD.
    let fd = reader.as_raw_fd();
    let flags = unsafe { fcntl(fd, 3) }; // F_GETFL
    if flags < 0 || unsafe { fcntl(fd, 4, flags | 0x800) } < 0 {
        return None;
    } // F_SETFL | O_NONBLOCK
    let mut out = [0u8; 32];
    let n = reader.read(&mut out).ok()?;
    if n == out.len() {
        None
    } else {
        Some(out[..n].to_vec())
    }
}

pub(super) fn read_system_control() -> Option<i32> {
    let out = settings(&["get", "system", "cooling_fan_enable"], true)?;
    std::str::from_utf8(&out).ok()?.trim().parse().ok()
}

/// Settings readback verifies the switch, not OEM motor behavior.
fn set_system_control(enable: bool) -> bool {
    let want = i32::from(enable);
    if read_system_control() == Some(want) {
        return true;
    }
    settings(
        &[
            "put",
            "system",
            "cooling_fan_enable",
            if enable { "1" } else { "0" },
        ],
        false,
    )
    .is_some()
        && read_system_control() == Some(want)
}

extern "C" {
    fn setsid() -> i32;
    fn getsid(pid: i32) -> i32;
    fn fcntl(fd: i32, cmd: i32, ...) -> i32;
}

/// This process does not control PWM. It retains a private recovery channel and
/// reaps its own child. After unclean death it retries release without the app
/// or an extra su request. It never repairs a switch it didn't take over.
pub(super) fn supervise(name: &str, args: &[String]) -> io::Result<i32> {
    // Remain independent of the invoking app's terminal and process group.
    let pid = std::process::id() as i32;
    if unsafe { getsid(0) } != pid && unsafe { setsid() } < 0 {
        return Err(io::Error::last_os_error());
    }
    // Use the same boot-local lock until the old worker's recovery finishes.
    let addr = super::abstract_addr(format!("{name}_guard").as_bytes())?;
    let _instance = super::bind_abstract_with_retry(&addr)?;
    let (mut parent, worker) = UnixStream::pair()?;
    let mut child = Command::new(std::env::current_exe()?)
        .args(args.iter().skip(1).filter(|x| x.as_str() != "--supervise"))
        .arg("--guarded-worker")
        .stdin(Stdio::from(OwnedFd::from(worker)))
        .spawn()?;
    let mut debt = false;
    let mut buf = [0];
    loop {
        match parent.read(&mut buf) {
            Ok(0) => break,
            Ok(_) => {
                let released = buf[0] == b'R';
                if !released && buf[0] != b'T' {
                    break;
                }
                if !released {
                    debt = true;
                }
                let ok = set_system_control(released);
                if released && ok {
                    debt = false;
                }
                if parent.write_all(&[if ok { b'1' } else { b'0' }]).is_err() {
                    break;
                }
            }
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => {
                eprintln!("recovery channel: {e}");
                let _ = child.kill();
                // Unexpected transport failure makes ownership uncertain.
                debt = true;
                break;
            }
        }
    }
    drop(parent);
    let status = child.wait()?;
    if debt {
        let mut restored = false;
        for attempt in 1..=MAX_RESTORE_ATTEMPTS {
            if set_system_control(true) {
                restored = true;
                break;
            }
            eprintln!(
                "worker exited; system restore pending ({attempt}/{MAX_RESTORE_ATTEMPTS})"
            );
            thread::sleep(RELEASE_RETRY);
        }
        if restored {
            eprintln!("system fan switch restored after worker exit");
        } else {
            eprintln!("system fan switch restore gave up after {MAX_RESTORE_ATTEMPTS} attempts");
        }
    }
    Ok(status.code().unwrap_or(1))
}
