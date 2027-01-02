//! Runs the shared tuple corpus through a real Native Image host:
//! `functional-tuple-native-host <ores-aot> <its sha256>`, from the repository root.
#![forbid(unsafe_code)]

use guest_host_checks::{blob, quiet, require, run, sha256, Finished, Json, Result, GUEST_LIMIT};
use std::collections::BTreeSet;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

const CORPUS: &str = "src/test/resources/atto/functional-tuple/net-native-tuple-corpus-v1.json";
const CORPUS_BLOB: &str = "d9c3aa4bdb6df10b0a97d384fc5a0d9e7ab09aec";
const KINDS: [(&str, usize); 3] = [("positive", 13), ("negative", 8), ("overflow", 2)];
/// One for each negative guest, in corpus order.
const DIAGNOSTICS: [&str; 8] = [
    "E_TUPLE_PATTERN: duplicate or reserved binding",
    "E_TUPLE_PATTERN: exact flat int tuple required",
    "E_TUPLE_PATTERN: singleton requires trailing comma",
    "unknown name '_'",
    "E_TUPLE_PATTERN: exact int source provenance required",
    "unknown name 'missing'",
    "E_TUPLE_PATTERN: typed discard",
    "E_TUPLE_PATTERN: exact int source provenance required",
];

fn returned(done: &Finished, expected: i64) -> bool {
    done.exit.map(i64::from) == Some(expected) && done.stdout.is_empty() && quiet(&done.stderr)
}

fn refused(done: &Finished, message: &str) -> bool {
    done.exit == Some(1) && done.stdout.is_empty() && done.err_text().contains(message)
}

fn host(binary: &Path, arguments: &[&str], source: Option<&Path>) -> Result<Finished> {
    let mut command = Command::new(binary);
    command.args(arguments);
    if let Some(source) = source { command.arg(source); }
    run(&mut command, GUEST_LIMIT)
}

fn check(binary: &Path, pin: &str, work: &Path) -> Result<()> {
    let image = fs::read(binary).map_err(|problem| problem.to_string())?;
    require(image.starts_with(b"\x7fELF") && sha256(binary)? == pin, || "native host identity".into())?;
    let info = host(binary, &["--build-info"], None)?;
    require(info.exit == Some(0) && info.stderr.is_empty(), || info.show())?;
    let text = String::from_utf8_lossy(&info.stdout).trim().to_string();
    let mode = Json::parse(&text)?;
    require(mode.get("build_mode")?.text()? == "aot" && mode.get("guest_execution")?.text()? == "interpreter-no-jit", || text.clone())?;
    require(*mode.get("full_guest_aot_proven")? == Json::Bool(false), || "unverified full guest AOT claim".into())?;
    println!("NATIVE_HOST_SHA256 {pin}");
    println!("NATIVE_HOST_BUILD_INFO {text}");

    let corpus_file = Path::new(CORPUS);
    require(blob(corpus_file)? == CORPUS_BLOB, || "canonical corpus".into())?;
    let corpus = Json::parse(&fs::read_to_string(corpus_file).map_err(|problem| problem.to_string())?)?;
    require(corpus.get("schema")?.text()? == "atto.net.scalar-tuple-guest.v1", || "schema".into())?;
    let mut seen = BTreeSet::new();
    for (kind, count) in KINDS {
        let rows = corpus.get(kind)?.list()?;
        require(rows.len() == count, || format!("{kind}: {} guests, expected {count}", rows.len()))?;
        for row in rows {
            let id = row.get("id")?.text()?;
            require(!id.is_empty() && id.bytes().all(|byte| matches!(byte, b'a'..=b'z' | b'0'..=b'9' | b'-')) && seen.insert(id),
                || format!("bad or repeated id {id:?}"))?;
        }
    }

    for (kind, _) in KINDS {
        for (index, row) in corpus.get(kind)?.list()?.iter().enumerate() {
            let id = row.get("id")?.text()?;
            let text = row.get("source")?.text()?;
            let source = work.join(format!("{id}.atto"));
            fs::write(&source, text).map_err(|problem| problem.to_string())?;
            let pinned = sha256(&source)?;
            let checked = host(binary, &["--mode=aot", "--strict-atto-standalone", "--check"], Some(&source))?;
            let result = host(binary, &["--mode=aot", "--strict-atto-standalone"], Some(&source))?;
            let passed = match kind {
                "positive" => {
                    let expected = row.get("expected")?.int()?;
                    require((0..=255).contains(&expected), || format!("{id}: process status range"))?;
                    checked.exit == Some(0) && returned(&result, expected)
                }
                "negative" => refused(&checked, DIAGNOSTICS[index]) && refused(&result, DIAGNOSTICS[index]),
                _ => checked.exit == Some(0) && refused(&result, "ORES_I64_OVERFLOW"),
            };
            require(passed, || format!("{kind} {id}\n  check: {}\n  run: {}", checked.show(), result.show()))?;
            require(sha256(&source)? == pinned && sha256(binary)? == pin, || format!("{id}: source or compiler changed"))?;
            println!("NATIVE_HOST_TUPLE_PASS {kind} {id} {pinned}");
        }
    }
    println!("NATIVE_HOST_TUPLE_CORPUS_PASS positive=13 negative=8 overflow=2");
    Ok(())
}

fn main() -> std::process::ExitCode {
    let arguments: Vec<_> = std::env::args_os().skip(1).collect();
    let [binary, pin] = arguments.as_slice() else {
        eprintln!("usage: functional-tuple-native-host <ores-aot> <sha256>");
        return 2.into();
    };
    let work = std::env::temp_dir().join(format!("atto-tuple-native-host-{}", std::process::id()));
    let result = fs::create_dir(&work).map_err(|problem| problem.to_string()).and_then(|_| {
        let checked = PathBuf::from(binary).canonicalize().map_err(|problem| problem.to_string())
            .and_then(|binary| check(&binary, &pin.to_string_lossy(), &work));
        let _ = fs::remove_dir_all(&work);
        checked
    });
    match result {
        Ok(()) => 0.into(),
        Err(problem) => { eprintln!("FUNCTIONAL_TUPLE_NATIVE_HOST_FAILED: {problem}"); 1.into() }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use guest_host_checks::INTERPRETER_WARNING;

    fn done(exit: i32, stdout: &str, stderr: &str) -> Finished {
        Finished { exit: Some(exit), stdout: stdout.into(), stderr: stderr.into() }
    }

    #[test]
    fn a_result_needs_the_exact_status_and_no_other_output() {
        assert!(returned(&done(13, "", ""), 13));
        assert!(returned(&done(13, "", INTERPRETER_WARNING), 13));
        assert!(!returned(&done(12, "", ""), 13));
        assert!(!returned(&done(13, "x", ""), 13));
        assert!(!returned(&done(13, "", "other warning"), 13));
    }

    #[test]
    fn a_refusal_needs_its_message_and_status_one() {
        assert!(refused(&done(1, "", "x ORES_I64_OVERFLOW y"), "ORES_I64_OVERFLOW"));
        assert!(!refused(&done(1, "", "other"), "ORES_I64_OVERFLOW"));
        assert!(!refused(&done(0, "", "ORES_I64_OVERFLOW"), "ORES_I64_OVERFLOW"));
        assert!(!refused(&done(1, "x", "ORES_I64_OVERFLOW"), "ORES_I64_OVERFLOW"));
    }
}
