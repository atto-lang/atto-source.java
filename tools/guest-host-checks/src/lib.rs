//! What the guest checkers share: a small JSON reader, hashes and a bounded process runner.
//! Standard library only, so the checks need no download.
#![forbid(unsafe_code)]

use std::collections::BTreeMap;
use std::ffi::OsStr;
use std::io::Read;
use std::path::Path;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

pub type Result<T> = std::result::Result<T, String>;

/// How long one guest may take.
pub const GUEST_LIMIT: Duration = Duration::from_secs(90);

pub fn require(condition: bool, message: impl FnOnce() -> String) -> Result<()> {
    if condition { Ok(()) } else { Err(message()) }
}

#[derive(Debug, Clone, PartialEq)]
pub enum Json {
    Null,
    Bool(bool),
    Int(i64),
    Text(String),
    List(Vec<Json>),
    Object(BTreeMap<String, Json>),
}

impl Json {
    pub fn parse(text: &str) -> Result<Json> {
        let mut reader = Reader { bytes: text.as_bytes(), at: 0 };
        let value = reader.value(0)?;
        reader.space();
        require(reader.at == reader.bytes.len(), || reader.problem("text after the value"))?;
        Ok(value)
    }

    pub fn get(&self, key: &str) -> Result<&Json> {
        match self {
            Json::Object(fields) => fields.get(key).ok_or_else(|| format!("missing field {key}")),
            _ => Err(format!("no field {key}: not an object")),
        }
    }

    pub fn find(&self, key: &str) -> Option<&Json> { self.get(key).ok() }

    pub fn text(&self) -> Result<&str> {
        match self { Json::Text(value) => Ok(value), other => Err(format!("not a string: {other:?}")) }
    }

    pub fn int(&self) -> Result<i64> {
        match self { Json::Int(value) => Ok(*value), other => Err(format!("not an integer: {other:?}")) }
    }

    pub fn list(&self) -> Result<&[Json]> {
        match self { Json::List(values) => Ok(values), other => Err(format!("not a list: {other:?}")) }
    }
}

struct Reader<'a> { bytes: &'a [u8], at: usize }

impl Reader<'_> {
    fn problem(&self, what: &str) -> String { format!("JSON byte {}: {what}", self.at) }
    fn peek(&self) -> Option<u8> { self.bytes.get(self.at).copied() }
    fn space(&mut self) {
        while matches!(self.peek(), Some(b' ' | b'\t' | b'\r' | b'\n')) { self.at += 1; }
    }
    fn expect(&mut self, text: &str) -> Result<()> {
        require(self.bytes[self.at..].starts_with(text.as_bytes()), || self.problem(&format!("expected {text}")))?;
        self.at += text.len();
        Ok(())
    }

    fn value(&mut self, depth: usize) -> Result<Json> {
        require(depth < 32, || self.problem("nested too deeply"))?;
        self.space();
        match self.peek() {
            Some(b'{') => {
                let mut fields = BTreeMap::new();
                self.items(b'{', b'}', |reader| {
                    reader.space();
                    let key = reader.string()?;
                    reader.space();
                    reader.expect(":")?;
                    let value = reader.value(depth + 1)?;
                    require(fields.insert(key.clone(), value).is_none(), || reader.problem(&format!("field {key} twice")))
                })?;
                Ok(Json::Object(fields))
            }
            Some(b'[') => {
                let mut values = Vec::new();
                self.items(b'[', b']', |reader| { values.push(reader.value(depth + 1)?); Ok(()) })?;
                Ok(Json::List(values))
            }
            Some(b'"') => self.string().map(Json::Text),
            Some(b't') => self.expect("true").map(|_| Json::Bool(true)),
            Some(b'f') => self.expect("false").map(|_| Json::Bool(false)),
            Some(b'n') => self.expect("null").map(|_| Json::Null),
            Some(b'-' | b'0'..=b'9') => {
                let start = self.at;
                while matches!(self.peek(), Some(b'-' | b'+' | b'.' | b'e' | b'E' | b'0'..=b'9')) { self.at += 1; }
                std::str::from_utf8(&self.bytes[start..self.at]).ok().and_then(|digits| digits.parse().ok())
                    .map(Json::Int).ok_or_else(|| self.problem("only 64-bit integers are supported"))
            }
            _ => Err(self.problem("expected a value")),
        }
    }

    fn items(&mut self, open: u8, close: u8, mut item: impl FnMut(&mut Self) -> Result<()>) -> Result<()> {
        debug_assert_eq!(self.peek(), Some(open));
        self.at += 1;
        self.space();
        if self.peek() == Some(close) { self.at += 1; return Ok(()); }
        loop {
            item(self)?;
            self.space();
            match self.peek() {
                Some(b',') => self.at += 1,
                Some(byte) if byte == close => { self.at += 1; return Ok(()); }
                _ => return Err(self.problem("expected a comma or the end")),
            }
        }
    }

    fn string(&mut self) -> Result<String> {
        self.expect("\"")?;
        let mut out = Vec::new();
        loop {
            let byte = self.peek().ok_or_else(|| self.problem("unfinished string"))?;
            self.at += 1;
            match byte {
                b'"' => return String::from_utf8(out).map_err(|_| self.problem("invalid UTF-8")),
                b'\\' => {
                    let escape = self.peek().ok_or_else(|| self.problem("unfinished string"))?;
                    self.at += 1;
                    let character = match escape {
                        b'"' | b'\\' | b'/' => escape as char,
                        b'n' => '\n', b't' => '\t', b'r' => '\r', b'b' => '\u{8}', b'f' => '\u{c}',
                        b'u' => {
                            let digits = self.bytes.get(self.at..self.at + 4)
                                .filter(|digits| digits.iter().all(u8::is_ascii_hexdigit))
                                .and_then(|digits| std::str::from_utf8(digits).ok())
                                .ok_or_else(|| self.problem("bad \\u escape"))?;
                            self.at += 4;
                            // A surrogate half is refused: no shared guest uses one.
                            u32::from_str_radix(digits, 16).ok().and_then(char::from_u32)
                                .ok_or_else(|| self.problem("unsupported \\u escape"))?
                        }
                        _ => return Err(self.problem("unknown escape")),
                    };
                    out.extend_from_slice(character.encode_utf8(&mut [0; 4]).as_bytes());
                }
                0..=0x1f => return Err(self.problem("control character in a string")),
                _ => out.push(byte),
            }
        }
    }
}

pub fn quote(text: &str) -> String {
    let mut out = String::from("\"");
    for character in text.chars() {
        match character {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            control if (control as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", control as u32)),
            other => out.push(other),
        }
    }
    out + "\""
}

/// What a finished process left behind. `exit` is empty for a timeout or a signal.
#[derive(Debug)]
pub struct Finished { pub exit: Option<i32>, pub stdout: Vec<u8>, pub stderr: Vec<u8> }

impl Finished {
    pub fn err_text(&self) -> String { String::from_utf8_lossy(&self.stderr).into_owned() }
    pub fn show(&self) -> String {
        format!("exit={:?} stdout={:?} stderr={:?}", self.exit, String::from_utf8_lossy(&self.stdout), self.err_text())
    }
}

/// Runs a command and stops it, and only it, when it takes longer than `limit`.
pub fn run(command: &mut Command, limit: Duration) -> Result<Finished> {
    let mut child = command.stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped()).spawn()
        .map_err(|problem| format!("cannot start {command:?}: {problem}"))?;
    let mut out = child.stdout.take().ok_or("no stdout pipe")?;
    let mut err = child.stderr.take().ok_or("no stderr pipe")?;
    let out = std::thread::spawn(move || { let mut all = Vec::new(); out.read_to_end(&mut all).map(|_| all) });
    let err = std::thread::spawn(move || { let mut all = Vec::new(); err.read_to_end(&mut all).map(|_| all) });
    let started = Instant::now();
    let status = loop {
        if let Some(status) = child.try_wait().map_err(|problem| problem.to_string())? { break Some(status); }
        if started.elapsed() > limit {
            child.kill().map_err(|problem| problem.to_string())?;
            child.wait().map_err(|problem| problem.to_string())?;
            break None;
        }
        std::thread::sleep(Duration::from_millis(5));
    };
    let read = |reader: std::thread::JoinHandle<std::io::Result<Vec<u8>>>| {
        reader.join().map_err(|_| "output reader failed".to_string())?.map_err(|problem| problem.to_string())
    };
    let (stdout, mut stderr) = (read(out)?, read(err)?);
    if status.is_none() { stderr.extend_from_slice(format!("TIMEOUT ({limit:?})").as_bytes()); }
    Ok(Finished { exit: status.and_then(|status| status.code()), stdout, stderr })
}

/// The first word a command prints, which is how the hash tools answer.
pub fn first_word<S: AsRef<OsStr>>(program: &str, arguments: &[S]) -> Result<String> {
    let done = run(Command::new(program).args(arguments), GUEST_LIMIT)?;
    require(done.exit == Some(0), || format!("{program} failed: {}", done.show()))?;
    String::from_utf8_lossy(&done.stdout).split_whitespace().next().map(str::to_string)
        .ok_or_else(|| format!("{program} printed nothing"))
}

/// Linux has `sha256sum`; macOS has `shasum`.
pub fn sha256(file: &Path) -> Result<String> {
    let found = if cfg!(target_os = "macos") {
        first_word("shasum", &[OsStr::new("-a"), OsStr::new("256"), file.as_os_str()])?
    } else {
        first_word("sha256sum", &[file.as_os_str()])?
    };
    require(found.len() == 64 && found.bytes().all(|byte| byte.is_ascii_hexdigit()), || format!("not a SHA-256: {found}"))?;
    Ok(found)
}

/// The Git blob hash of the file's exact bytes.
pub fn blob(file: &Path) -> Result<String> {
    first_word("git", &[OsStr::new("hash-object"), OsStr::new("--no-filters"), file.as_os_str()])
}

/// What the engine says on stderr when a native host was built with the interpreter-only
/// runtime, as `-Pnative-aot` is. The launcher keeps this message on purpose.
pub const INTERPRETER_WARNING: &str = "\
[engine] WARNING: The polyglot engine uses a fallback runtime that does not support runtime compilation to native code.
Execution without runtime compilation will negatively impact the guest application performance.
The following cause was found: The fallback runtime was explicitly selected using the -Dtruffle.UseFallbackRuntime option.
For more information see: https://www.graalvm.org/latest/reference-manual/embed-languages/#runtime-optimization-support.
To disable this warning use the '--engine.WarnInterpreterOnly=false' option or the '-Dpolyglot.engine.WarnInterpreterOnly=false' system property.
";

/// True for no stderr at all, or for exactly the interpreter warning, once.
pub fn quiet(stderr: &[u8]) -> bool { stderr.is_empty() || stderr == INTERPRETER_WARNING.as_bytes() }

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_the_json_the_manifests_use() {
        let value = Json::parse(r#" {"a": [1, -2, true, null], "b": "x\n\"\u0041é"} "#).unwrap();
        assert_eq!(value.get("a").unwrap().list().unwrap()[1].int().unwrap(), -2);
        assert_eq!(value.get("b").unwrap().text().unwrap(), "x\n\"Aé");
        assert!(value.find("c").is_none());
    }

    #[test]
    fn refuses_malformed_json() {
        for bad in ["", "{", "[1,]", "{\"a\":1,\"a\":2}", "1 2", "\"\\x\"", "1.5", "\"a", "{\"a\" 1}", "\"\\ud800\"", "tru"] {
            assert!(Json::parse(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn quoting_can_be_read_back() {
        let text = "a \"b\" \\ \n \u{1} é";
        assert_eq!(Json::parse(&quote(text)).unwrap(), Json::Text(text.into()));
    }

    #[test]
    fn only_the_exact_warning_counts_as_quiet() {
        assert!(quiet(b""));
        assert!(quiet(INTERPRETER_WARNING.as_bytes()));
        assert!(!quiet(format!("{INTERPRETER_WARNING}{INTERPRETER_WARNING}").as_bytes()));
        assert!(!quiet(format!("{INTERPRETER_WARNING}x").as_bytes()));
        assert!(!quiet(&INTERPRETER_WARNING.as_bytes()[1..]));
        assert!(!quiet(b"error"));
    }

    #[test]
    fn a_slow_process_is_stopped() {
        let done = run(Command::new("sleep").arg("30"), Duration::from_millis(100)).unwrap();
        assert_eq!(done.exit, None);
        assert!(done.err_text().contains("TIMEOUT"));
    }

    #[test]
    fn keeps_exit_status_and_both_streams() {
        let done = run(Command::new("sh").args(["-c", "printf out; printf err >&2; exit 13"]), GUEST_LIMIT).unwrap();
        assert_eq!((done.exit, done.stdout.as_slice(), done.stderr.as_slice()), (Some(13), &b"out"[..], &b"err"[..]));
    }
}
