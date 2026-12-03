//! tmls for Android: the Kotlin-facing API over `client-core` (spec ARCH-2).
//!
//! Free functions for one-shot commands and argv builders; [`list::Core`] for the session
//! list (plan M3). `client-core` itself stays Android-free.

uniffi::setup_scaffolding!();

pub mod list;

fn key(host: String, name: String) -> client_core::SessionKey {
    client_core::SessionKey { host, name }
}

/// What the app shows as the core's version: `core X.Y.Z`.
#[uniffi::export]
pub fn version() -> String {
    format!("core {}", env!("CARGO_PKG_VERSION"))
}

/// How many herdr agent-detection rule files `client-core` has built in, and the herdr commit
/// they come from: a cheap call that only works if `client-core` linked into the library.
#[uniffi::export]
pub fn agent_rules() -> AgentRules {
    AgentRules {
        count: client_core::detect::RULE_FILES.len() as u32,
        herdr_commit: client_core::detect::HERDR_COMMIT.to_string(),
    }
}

#[derive(uniffi::Record, Debug, PartialEq, Eq)]
pub struct AgentRules {
    pub count: u32,
    pub herdr_commit: String,
}

/// What the app's local machine is called inside `client-core` (spec HOST-7): never a host, so
/// `client-core` never takes its "run tmux here, without ssh" branch on Android.
pub const LOCAL_NAME: &str = "tmls-app";

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CoreError {
    // not `message`: Kotlin's Throwable already has one
    #[error("{reason}")]
    Failed { reason: String },
}

impl CoreError {
    fn from_display(error: impl std::fmt::Display) -> CoreError {
        CoreError::Failed { reason: error.to_string() }
    }
}

/// Sets environment variables of this process (`PATH` with the app's `bin` first, `HOME`,
/// `TMPDIR`), which every command `client-core` starts inherits. Call once, at start, before
/// any other call into the core.
#[uniffi::export]
pub fn set_env(vars: std::collections::HashMap<String, String>) {
    for (key, value) in vars {
        // SAFETY: called once at app start, before the core starts any thread; the JVM's own
        // threads do not read the environment through libc concurrently in practice (the same
        // trade-off Termux makes). A later API may pass the environment per command instead.
        unsafe { std::env::set_var(key, value) };
    }
}

/// From now on every ssh `client-core` starts shares one connection per host through sockets in
/// `dir` (spec HOST-6). `dir` must be short enough for a Unix socket path (`control_dir`'s rule:
/// at most 46 bytes, no whitespace or `%`).
#[uniffi::export]
pub fn use_control_master(dir: String) -> Result<(), CoreError> {
    // The same rule as `client_core::tmux::control_dir` (which names its own directory, so it
    // cannot check one given here): ControlPath is not quoted, and `%` starts an ssh token.
    let plain = !dir.bytes().any(|b| b.is_ascii_whitespace() || b == b'%');
    if !plain || dir.len() + 44 > 90 {
        return Err(CoreError::Failed { reason: format!("control dir {dir} is too long or has whitespace or %") });
    }
    client_core::tmux::use_control_master(std::path::Path::new(&dir)).map_err(CoreError::from_display)
}

/// The argv `client-core` uses to run `command` on `host` without ever prompting (the
/// listing's ssh: keepalive, the shared connection once switched on, BatchMode, ConnectTimeout).
#[uniffi::export]
pub fn ssh_argv(host: String, command: String) -> Vec<String> {
    let mut argv = client_core::tmux::ssh_base(&host, &["-o", "BatchMode=yes", "-o", "ConnectTimeout=5"]);
    argv.push(command);
    argv
}

/// `client-core`'s start of every ssh argv: `ssh`, keepalive, the shared connection once
/// switched on, `flags`, then `host` (the caller adds a command, if any).
#[uniffi::export]
pub fn ssh_base(host: String, flags: Vec<String>) -> Vec<String> {
    let flags: Vec<&str> = flags.iter().map(String::as_str).collect();
    client_core::tmux::ssh_base(&host, &flags)
}

/// The argv for a terminal attached to session `name` on `host` (`ssh -t HOST tmux attach`).
#[uniffi::export]
pub fn attach_argv(host: String, name: String) -> Vec<String> {
    client_core::tmux::attach_argv(&key(host, name), LOCAL_NAME)
}

/// The argv for a terminal on session `name` on `host` that creates the session when there is
/// none (`ssh -t HOST tmux new-session -A -s NAME`): M2's "type a session name" picker. Check the
/// name with [`valid_session_name`] first.
#[uniffi::export]
pub fn open_argv(host: String, name: String) -> Vec<String> {
    let mut argv = client_core::tmux::ssh_base(&host, &["-t"]);
    argv.push(format!("tmux -u new-session -A -s {}", shell_quote(&name)));
    argv
}

/// Why tmux cannot use `name` as a session name as it is (for the user), or nothing.
#[uniffi::export]
pub fn session_name_problem(name: String) -> Option<String> {
    client_core::tmux::valid_session_name(&name).err()
}

/// The argv that prints `host`'s tmux prefix key (`C-b` unless the host's tmux sets another),
/// for the extra-keys row's PREFIX key (spec KB-1). It asks the running server and fails when
/// there is none: starting one here (`start-server`) races the tab's own `new-session`, and the
/// tab can attach to a server that is exiting for want of sessions ("server exited unexpectedly").
#[uniffi::export]
pub fn prefix_argv(host: String) -> Vec<String> {
    ssh_argv(host, "tmux show-options -gv prefix".to_string())
}

/// KB-8: types `text` into session `name` on `host` and presses Enter, the way desktop tmls
/// sends (`tmux::send_text_argv`): a paste buffer on the host, pasted as a bracketed paste
/// when the program asks for one, then Enter 0.2 s later on the host itself. Sending Enter
/// through the terminal instead lets ssh deliver it in the same read as the paste, and Claude
/// Code then takes it for part of the paste and does not submit.
#[uniffi::export]
pub fn send_text(host: String, name: String, text: String) -> Result<(), CoreError> {
    let argv = client_core::tmux::send_text_argv(&key(host, name), None, &client_core::tmux::buffer_name(), LOCAL_NAME);
    client_core::tmux::run_with_stdin(&argv, text.as_bytes(), std::time::Duration::from_secs(20))
        .map(|_| ())
        .map_err(|e| CoreError::Failed { reason: format!("{e:#}") })
}

/// The argv that prints the names of `host`'s tmux sessions, one per line, and nothing (not
/// an error) when its tmux has no server running. M2's stopgap for the session list (M3).
#[uniffi::export]
pub fn list_sessions_argv(host: String) -> Vec<String> {
    ssh_argv(host, LIST_SESSIONS.to_string())
}

/// Renames session `name` on `host` (check `new_name` with [`session_name_problem`] first).
#[uniffi::export]
pub fn rename_argv(host: String, name: String, new_name: String) -> Vec<String> {
    client_core::tmux::rename_argv(&key(host, name), &new_name, LOCAL_NAME)
}

/// Ends session `name` on `host` and everything running in it.
#[uniffi::export]
pub fn kill_argv(host: String, name: String) -> Vec<String> {
    client_core::tmux::kill_argv(&key(host, name), LOCAL_NAME)
}

/// Prints what the session's pane (`pane`, else its current one) shows now.
#[uniffi::export]
pub fn capture_argv(host: String, name: String, pane: Option<String>) -> Vec<String> {
    client_core::tmux::capture_argv(&key(host, name), pane.as_deref(), LOCAL_NAME)
}

/// Presses `keys` (a tmux key name: `1`, `Escape`, `Enter`) in the session's pane.
#[uniffi::export]
pub fn send_keys_argv(host: String, name: String, pane: Option<String>, keys: String) -> Vec<String> {
    client_core::tmux::send_keys_argv(&key(host, name), pane.as_deref(), &keys, LOCAL_NAME)
}

/// Creates session `name` on `host`, detached, with a shell in `folder` (empty: `~`). Fails
/// (exit 3, saying why) when the folder is missing or the session exists.
#[uniffi::export]
pub fn new_session_argv(host: String, folder: String, name: String) -> Vec<String> {
    let req = client_core::NewSession { host, folder, name, start: client_core::Start::Shell, size: None };
    client_core::tmux::new_session_argv(&req, LOCAL_NAME)
}

/// The attach command as typed in a shell: the list's "Copy attach command" (LIST-4).
#[uniffi::export]
pub fn attach_text(host: String, name: String) -> String {
    client_core::tmux::attach_text(&key(host, name), LOCAL_NAME)
}

const LIST_SESSIONS: &str = "tmux list-sessions -F '#{session_name}' 2>/dev/null; true";

/// One word for a POSIX shell: as it is when it only has safe characters, else in single quotes.
fn shell_quote(word: &str) -> String {
    let safe = !word.is_empty() && word.bytes().all(|b| b.is_ascii_alphanumeric() || b"-_./@%+=,".contains(&b));
    if safe { word.to_string() } else { format!("'{}'", word.replace('\'', "'\\''")) }
}

/// Runs `argv` as `client-core` runs every command (`tmux::run`: killed with its process group
/// after `timeout_ms`), resolving the program through this process's `PATH`; what it printed on
/// stdout, or why it failed.
#[uniffi::export]
pub fn run(argv: Vec<String>, timeout_ms: u64) -> Result<String, CoreError> {
    client_core::tmux::run(&argv, std::time::Duration::from_millis(timeout_ms)).map_err(|e| CoreError::Failed { reason: format!("{e:#}") })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn list_sessions_asks_tmux_on_the_host() {
        let argv = list_sessions_argv("desk".into());
        assert_eq!(argv.last().map(String::as_str), Some(LIST_SESSIONS));
        assert!(argv.contains(&"desk".to_string()));
    }

    #[test]
    fn session_argv_builders_go_through_ssh() {
        assert_eq!(kill_argv("desk".into(), "w".into()).last().unwrap(), "tmux kill-session -t '=w'");
        assert_eq!(rename_argv("desk".into(), "w".into(), "v".into()).last().unwrap(), "tmux rename-session -t '=w' -- 'v'");
        assert!(capture_argv("desk".into(), "w".into(), None).last().unwrap().starts_with("tmux capture-pane"));
        assert_eq!(attach_text("desk".into(), "w".into()), "ssh -t desk 'tmux -u attach -t =w'");
    }

    #[test]
    fn version_names_the_crate_version() {
        assert_eq!(version(), format!("core {}", env!("CARGO_PKG_VERSION")));
    }

    #[test]
    fn ssh_argv_ends_with_host_and_command() {
        let argv = ssh_argv("box".to_string(), "true".to_string());
        assert_eq!(argv[0], "ssh");
        assert!(argv.windows(2).any(|w| w == ["-o", "BatchMode=yes"]));
        assert_eq!(&argv[argv.len() - 2..], ["box", "true"]);
    }

    #[test]
    fn attach_argv_goes_through_ssh_for_every_host() {
        let argv = attach_argv("phone".to_string(), "work".to_string());
        assert_eq!(argv[0], "ssh");
        assert!(argv.contains(&"-t".to_string()));
    }

    #[test]
    fn open_argv_creates_or_attaches_with_a_quoted_name() {
        let argv = open_argv("box".to_string(), "it's".to_string());
        assert_eq!(argv.last().unwrap(), "tmux -u new-session -A -s 'it'\\''s'");
        assert_eq!(argv[argv.len() - 2], "box");
        assert!(argv.contains(&"-t".to_string()));
        assert_eq!(open_argv("box".into(), "work".into()).last().unwrap(), "tmux -u new-session -A -s work");
    }

    #[test]
    fn session_names_are_checked_by_client_core() {
        assert!(session_name_problem("work".into()).is_none());
        assert!(session_name_problem("a.b".into()).is_some());
    }

    #[test]
    fn run_reports_output_and_failure() {
        assert_eq!(run(vec!["echo".into(), "hi".into()], 5000).unwrap().trim(), "hi");
        assert!(run(vec!["false".into()], 5000).is_err());
    }

    #[test]
    fn control_dir_must_fit_a_socket_path() {
        assert!(use_control_master("/".to_string() + &"x".repeat(60)).is_err());
    }

    #[test]
    fn agent_rules_come_from_client_core() {
        let rules = agent_rules();
        assert!(rules.count > 0);
        assert_eq!(rules.herdr_commit.len(), 40);
    }
}
