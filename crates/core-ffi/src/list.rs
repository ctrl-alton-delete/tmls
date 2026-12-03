//! The session list's core (plan M3, spec LIST-1…LIST-5, HOST-7, NF-5): `client-core`'s
//! configuration and [`Poller`] behind one object, and the list as the app shows it, already in
//! order ([`arrange`]), handed to a Kotlin listener whenever it changes.

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use client_core::config::tmls_slug;
use client_core::{Config, HostSnapshot, Poller, SessionInfo, SessionKey, Status, KITTY};

use crate::{CoreError, LOCAL_NAME};

/// What a session is doing (`client_core::Status`).
#[derive(uniffi::Enum, Clone, Copy, Debug, PartialEq, Eq)]
pub enum SessionStatus {
    Running,
    Waiting,
    Unseen,
    Error,
    Idle,
}

impl From<Status> for SessionStatus {
    fn from(status: Status) -> Self {
        match status {
            Status::Running => SessionStatus::Running,
            Status::Waiting => SessionStatus::Waiting,
            Status::Unseen => SessionStatus::Unseen,
            Status::Error => SessionStatus::Error,
            Status::Idle => SessionStatus::Idle,
        }
    }
}

/// One row of the list (LIST-2).
#[derive(uniffi::Record, Clone, Debug, PartialEq)]
pub struct Session {
    pub host: String,
    pub name: String,
    pub status: SessionStatus,
    /// The mark tmls draws: `●` `?` `◆` `✕` `○`.
    pub mark: String,
    /// What a waiting agent asks for ("permission prompt").
    pub reason: Option<String>,
    /// The agent CLI's id in herdr's rules (`claude`, `codex`, `pi`); none for a shell.
    pub agent: Option<String>,
    /// Claude's name for the conversation.
    pub title: Option<String>,
    pub context_pct: Option<u8>,
    /// Attached tmux clients (this app's tab counts once attached).
    pub attached: u32,
    /// Seconds since the session's newest output, by the host's clock.
    pub last_output_age_s: Option<u64>,
    /// Pinned here or in desktop tmls (the shared `pins` file, LIST-3).
    pub pinned: bool,
}

/// One host's part of the list: its header and its sessions, in order.
#[derive(uniffi::Record, Clone, Debug, PartialEq)]
pub struct HostListing {
    pub host: String,
    /// The host has answered at least once since the list started.
    pub listed: bool,
    pub online: bool,
    /// Why the host is offline, when known.
    pub error: Option<String>,
    /// ssh wants a password, a key or a host-key answer (HOST-5: `· offline (auth)`).
    pub needs_sign_in: bool,
    /// The host's accent colour, by its name in tmls's palette (`blue`, `teal`, …).
    pub color: String,
    pub sessions: Vec<Session>,
}

/// The whole list (LIST-1, LIST-3): the `top` sessions above every host, then each host.
#[derive(uniffi::Record, Clone, Debug, PartialEq)]
pub struct SessionList {
    pub top: Vec<Session>,
    pub hosts: Vec<HostListing>,
}

/// Told the new list each time it changes, on one of the core's threads.
#[uniffi::export(with_foreign)]
pub trait ListListener: Send + Sync {
    fn on_list(&self, list: SessionList);
}

/// What the polling threads and the app's calls share.
struct State {
    config: Config,
    /// The host listed first ("this phone", HOST-7), if it is a host at all.
    first: Option<String>,
    snapshots: BTreeMap<String, HostSnapshot>,
    listener: Option<Arc<dyn ListListener>>,
}

impl State {
    fn list(&self) -> SessionList {
        arrange(&self.config, self.first.as_deref(), &self.snapshots)
    }
}

/// `client-core`'s configuration and poller for the app (plan M3 `Core`).
#[derive(uniffi::Object)]
pub struct Core {
    dir: PathBuf,
    state: Arc<Mutex<State>>,
    /// The running poller and its period; `None` while the list is not watched.
    poller: Mutex<Option<(Poller, Duration, Duration)>>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Writes the reserved local name to `dir/name` (HOST-7, CONF-1) and loads the configuration
/// without this machine: the app has no tmux, but a test machine running this may.
fn load(dir: &Path) -> Config {
    let name = dir.join("name");
    if std::fs::read_to_string(&name).map(|t| t.trim() != LOCAL_NAME).unwrap_or(true) {
        let _ = std::fs::create_dir_all(dir);
        let _ = client_core::config::replace_file(&name, &format!("{LOCAL_NAME}\n"));
    }
    let mut config = Config::load(dir, &[]);
    config.local_name = LOCAL_NAME.to_string();
    config.hosts.retain(|host| host != LOCAL_NAME && host != KITTY);
    config
}

#[uniffi::export]
impl Core {
    /// Reads tmls's configuration in `config_dir` (`~/.config/tmls`), first making its `name`
    /// file the reserved `tmls-app` (HOST-7).
    #[uniffi::constructor]
    pub fn new(config_dir: String) -> Arc<Core> {
        let dir = PathBuf::from(config_dir);
        let config = load(&dir);
        let state = State { config, first: None, snapshots: BTreeMap::new(), listener: None };
        Arc::new(Core { dir, state: Arc::new(Mutex::new(state)), poller: Mutex::new(None) })
    }

    /// The hosts the list shows, in order.
    pub fn hosts(&self) -> Vec<String> {
        lock(&self.state).list().hosts.into_iter().map(|h| h.host).collect()
    }

    /// The list as it is now.
    pub fn list(&self) -> SessionList {
        lock(&self.state).list()
    }

    /// Lists `host` first (the phone, HOST-7); `None`: the `hosts` file's order.
    pub fn set_first_host(&self, host: Option<String>) {
        lock(&self.state).first = host;
        self.notify();
    }

    /// Reads the configuration again (the host editor changed `hosts`; tmls changed `pins` or
    /// `top`). A running poller restarts with the new hosts; listings of hosts that are gone
    /// are dropped.
    pub fn reload(&self) {
        let config = load(&self.dir);
        {
            let mut state = lock(&self.state);
            state.snapshots.retain(|host, _| config.hosts.contains(host));
            state.config = config;
        }
        let running = lock(&self.poller).take();
        if let Some((poller, period, timeout)) = running {
            drop(poller);
            self.start(period, timeout);
        }
        self.notify();
    }

    /// Lists every host now and then every `period_ms` (LIST-1); a host that does not answer
    /// within `timeout_ms` is offline. `listener` hears every change of the list, and the
    /// list as it is right away. Replaces a running poller and listener.
    pub fn start_polling(&self, listener: Arc<dyn ListListener>, period_ms: u64, timeout_ms: u64) {
        lock(&self.state).listener = Some(listener);
        drop(lock(&self.poller).take());
        self.start(Duration::from_millis(period_ms.max(1000)), Duration::from_millis(timeout_ms.max(1000)));
        self.notify();
    }

    /// Stops listing (the list is not on screen and nothing else needs it); the last listings
    /// are kept and shown until the next ones.
    pub fn stop_polling(&self) {
        drop(lock(&self.poller).take());
    }

    pub fn is_polling(&self) -> bool {
        lock(&self.poller).is_some()
    }

    /// Lists every host again now (LIST-5's pull to refresh; HOST-8's network change).
    pub fn refresh_now(&self) {
        if let Some((poller, ..)) = &*lock(&self.poller) {
            poller.refresh_now();
        }
    }

    /// Lists `host` again now (one of its tabs opened, closed or reattached).
    pub fn refresh_host(&self, host: String) {
        if let Some((poller, ..)) = &*lock(&self.poller) {
            poller.refresh_host(&host);
        }
    }

    /// Lists every host every `period_ms` from now on (`set_period(fg|bg)`).
    pub fn set_period(&self, period_ms: u64) {
        if let Some((poller, ..)) = &*lock(&self.poller) {
            let hosts = lock(&self.state).config.hosts.clone();
            poller.slow_down(&hosts, Some(Duration::from_millis(period_ms.max(1000))));
        }
    }

    /// Pins or unpins a session in the `pins` file desktop tmls shares (LIST-3, NF-7). The file
    /// is read again first: tmls may have changed it since.
    pub fn set_pinned(&self, host: String, name: String, pinned: bool) -> Result<(), CoreError> {
        let slug = tmls_slug(&SessionKey { host, name }, LOCAL_NAME);
        let mut pins = Config::load_pins(&self.dir).unwrap_or_else(|| lock(&self.state).config.pins.clone());
        if pinned {
            pins.insert(slug);
        } else {
            pins.remove(&slug);
        }
        Config::save_pins(&self.dir, &pins).map_err(|e| CoreError::Failed { reason: format!("{e:#}") })?;
        lock(&self.state).config.pins = pins;
        self.notify();
        Ok(())
    }

    /// The pinned sessions' slugs, as the `pins` file has them.
    pub fn pins(&self) -> Vec<String> {
        lock(&self.state).config.pins.iter().cloned().collect()
    }

    /// The session names listed above every host (the `top` file).
    pub fn top(&self) -> Vec<String> {
        lock(&self.state).config.top.clone()
    }
}

impl Core {
    fn start(&self, period: Duration, timeout: Duration) {
        let config = lock(&self.state).config.clone();
        let state = self.state.clone();
        let on_snapshot = Box::new(move |snapshot: HostSnapshot| {
            let (list, listener) = {
                let mut state = lock(&state);
                if !state.config.hosts.contains(&snapshot.host) {
                    return;
                }
                state.snapshots.insert(snapshot.host.clone(), snapshot);
                (state.list(), state.listener.clone())
            };
            if let Some(listener) = listener {
                listener.on_list(list);
            }
        });
        let poller = Poller::start(&config, period, timeout, on_snapshot);
        *lock(&self.poller) = Some((poller, period, timeout));
    }

    fn notify(&self) {
        let (list, listener) = {
            let state = lock(&self.state);
            (state.list(), state.listener.clone())
        };
        if let Some(listener) = listener {
            listener.on_list(list);
        }
    }
}

fn session(info: &SessionInfo, pins: &BTreeSet<String>) -> Session {
    Session {
        host: info.key.host.clone(),
        name: info.key.name.clone(),
        status: info.status.into(),
        mark: info.status.mark().to_string(),
        reason: info.reason.clone(),
        agent: info.tool.agent_id().map(str::to_string),
        title: info.title.clone(),
        context_pct: info.context_pct,
        attached: info.attached,
        last_output_age_s: info.last_output_age_s,
        pinned: pins.contains(&tmls_slug(&info.key, LOCAL_NAME)),
    }
}

fn color_name(color: client_core::HostColor) -> &'static str {
    use client_core::HostColor::*;
    match color {
        Blue => "blue",
        Teal => "teal",
        Violet => "violet",
        Green => "green",
        Amber => "amber",
        Rose => "rose",
    }
}

/// LIST-3's order. Above every host, the sessions named in `top`, in the file's order (and the
/// hosts' order for a name on several hosts). Then each host, `first` before the others and the
/// rest as the `hosts` file has them; in each, pinned sessions first, then waiting ones, then by
/// newest output, then by name.
pub fn arrange(config: &Config, first: Option<&str>, snapshots: &BTreeMap<String, HostSnapshot>) -> SessionList {
    let mut hosts: Vec<&String> = config.hosts.iter().collect();
    if let Some(first) = first {
        if let Some(at) = hosts.iter().position(|h| *h == first) {
            let host = hosts.remove(at);
            hosts.insert(0, host);
        }
    }
    let mut top: Vec<(usize, usize, Session)> = Vec::new();
    let mut listings = Vec::new();
    for (host_at, host) in hosts.iter().enumerate() {
        let snapshot = snapshots.get(*host);
        let mut rows: Vec<Session> = Vec::new();
        for info in snapshot.map(|s| s.sessions.as_slice()).unwrap_or_default() {
            if info.key.host == KITTY {
                continue;
            }
            let row = session(info, &config.pins);
            match config.top.iter().position(|name| *name == info.key.name) {
                Some(at) => top.push((at, host_at, row)),
                None => rows.push(row),
            }
        }
        rows.sort_by(|a, b| {
            let key = |s: &Session| (!s.pinned, s.status != SessionStatus::Waiting, s.last_output_age_s.unwrap_or(u64::MAX));
            key(a).cmp(&key(b)).then_with(|| a.name.cmp(&b.name))
        });
        let color = config.host_colors.get(*host).copied().unwrap_or_else(|| client_core::default_color(host));
        listings.push(HostListing {
            host: (*host).clone(),
            listed: snapshot.is_some(),
            online: snapshot.is_none_or(|s| s.online),
            error: snapshot.and_then(|s| s.error.clone()),
            needs_sign_in: snapshot.is_some_and(HostSnapshot::needs_sign_in),
            color: color_name(color).to_string(),
            sessions: rows,
        });
    }
    top.sort_by_key(|(at, host_at, _)| (*at, *host_at));
    SessionList { top: top.into_iter().map(|(.., s)| s).collect(), hosts: listings }
}

#[cfg(test)]
mod tests {
    use super::*;
    use client_core::Tool;

    fn info(host: &str, name: &str, status: Status, age: u64) -> SessionInfo {
        SessionInfo {
            key: SessionKey { host: host.into(), name: name.into() },
            status,
            reason: None,
            tool: Tool::Other,
            title: None,
            context_pct: None,
            attached: 0,
            last_output_age_s: Some(age),
            pid: None,
            session_id: None,
            pane: None,
            activity: None,
            last_reply: None,
        }
    }

    fn config(dir: &Path, hosts: &str, top: &str) -> Config {
        std::fs::create_dir_all(dir).unwrap();
        std::fs::write(dir.join("hosts"), hosts).unwrap();
        std::fs::write(dir.join("top"), top).unwrap();
        load(dir)
    }

    fn temp(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("core-ffi-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    fn names(listing: &HostListing) -> Vec<&str> {
        listing.sessions.iter().map(|s| s.name.as_str()).collect()
    }

    #[test]
    fn load_makes_the_name_file_the_reserved_name() {
        let dir = temp("name");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("name"), "alton-desktop\n").unwrap();
        std::fs::write(dir.join("hosts"), "alton-desktop\nphone\ntmls-app\n").unwrap();
        let config = load(&dir);
        assert_eq!(std::fs::read_to_string(dir.join("name")).unwrap(), "tmls-app\n");
        // the desktop's own name, copied over, no longer hides that host (CONF-1)
        assert_eq!(config.hosts, ["alton-desktop", "phone"]);
    }

    #[test]
    fn hosts_keep_the_files_order_with_the_phone_first() {
        let dir = temp("order");
        let config = config(&dir, "desk\ncachy\nphone\n", "");
        let list = arrange(&config, Some("phone"), &BTreeMap::new());
        let hosts: Vec<_> = list.hosts.iter().map(|h| h.host.as_str()).collect();
        assert_eq!(hosts, ["phone", "desk", "cachy"]);
        assert!(list.hosts.iter().all(|h| !h.listed && h.online));
    }

    #[test]
    fn sessions_are_pinned_then_waiting_then_newest() {
        let dir = temp("sort");
        let mut config = config(&dir, "desk\n", "");
        config.pins.insert(tmls_slug(&SessionKey { host: "desk".into(), name: "old".into() }, LOCAL_NAME));
        let snapshot = HostSnapshot {
            host: "desk".into(),
            online: true,
            error: None,
            sessions: vec![
                info("desk", "b", Status::Idle, 50),
                info("desk", "old", Status::Idle, 9000),
                info("desk", "ask", Status::Waiting, 400),
                info("desk", "a", Status::Running, 5),
            ],
        };
        let list = arrange(&config, None, &BTreeMap::from([("desk".to_string(), snapshot)]));
        assert_eq!(names(&list.hosts[0]), ["old", "ask", "a", "b"]);
        assert!(list.hosts[0].sessions[0].pinned);
        assert_eq!(list.hosts[0].sessions[1].mark, "?");
    }

    #[test]
    fn top_sessions_leave_their_host_for_the_top() {
        let dir = temp("top");
        let config = config(&dir, "desk\ncachy\n", "notes\nmail # comment\n");
        let snaps = BTreeMap::from([
            ("desk".to_string(), HostSnapshot { host: "desk".into(), online: true, error: None, sessions: vec![info("desk", "notes", Status::Idle, 1), info("desk", "work", Status::Idle, 1)] }),
            ("cachy".to_string(), HostSnapshot { host: "cachy".into(), online: true, error: None, sessions: vec![info("cachy", "mail", Status::Idle, 1), info("cachy", "notes", Status::Idle, 1)] }),
        ]);
        let list = arrange(&config, None, &snaps);
        let top: Vec<_> = list.top.iter().map(|s| format!("{}:{}", s.host, s.name)).collect();
        assert_eq!(top, ["desk:notes", "cachy:notes", "cachy:mail"]);
        assert_eq!(names(&list.hosts[0]), ["work"]);
        assert!(list.hosts[1].sessions.is_empty());
    }

    #[test]
    fn an_offline_host_says_why() {
        let dir = temp("offline");
        let config = config(&dir, "desk\n", "");
        let snap = HostSnapshot { host: "desk".into(), online: false, error: Some(client_core::poll::SIGN_IN_REQUIRED.into()), sessions: vec![] };
        let list = arrange(&config, None, &BTreeMap::from([("desk".to_string(), snap)]));
        assert!(list.hosts[0].listed && !list.hosts[0].online && list.hosts[0].needs_sign_in);
    }

    #[test]
    fn pins_go_to_the_shared_file() {
        let dir = temp("pins");
        config(&dir, "desk\n", "");
        let core = Core::new(dir.to_string_lossy().into_owned());
        core.set_pinned("desk".into(), "work".into(), true).unwrap();
        let file = std::fs::read_to_string(dir.join("pins")).unwrap();
        let slug = tmls_slug(&SessionKey { host: "desk".into(), name: "work".into() }, LOCAL_NAME);
        assert_eq!(file, format!("{slug}\n"));
        core.set_pinned("desk".into(), "work".into(), false).unwrap();
        assert_eq!(std::fs::read_to_string(dir.join("pins")).unwrap(), "");
    }

    struct Collect(Mutex<Vec<SessionList>>);
    impl ListListener for Collect {
        fn on_list(&self, list: SessionList) {
            lock(&self.0).push(list);
        }
    }

    #[test]
    fn an_unreachable_host_is_listed_offline() {
        let dir = temp("poll");
        // ssh to a host name that cannot resolve fails fast without the network
        config(&dir, "no-such-host.invalid\n", "");
        let core = Core::new(dir.to_string_lossy().into_owned());
        let seen = Arc::new(Collect(Mutex::new(Vec::new())));
        core.start_polling(seen.clone(), 60_000, 10_000);
        let deadline = std::time::Instant::now() + Duration::from_secs(20);
        while std::time::Instant::now() < deadline && !lock(&seen.0).iter().any(|l| l.hosts[0].listed) {
            std::thread::sleep(Duration::from_millis(50));
        }
        core.stop_polling();
        let lists = lock(&seen.0);
        assert!(!lists[0].hosts[0].listed, "the list as it is comes first");
        let listed = lists.iter().find(|l| l.hosts[0].listed).expect("a listing within 20 s");
        assert!(!listed.hosts[0].online);
    }
}
