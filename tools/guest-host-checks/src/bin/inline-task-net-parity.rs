//! Runs the inline task guests shared with atto-source.net on the real Java compiler:
//! `inline-task-net-parity <jvm|native>`, from the repository root, with `EXPECTED_HEAD` set.
//!
//! A guest either returns its `expected` number or is `refused` with a named error.
#![forbid(unsafe_code)]

use guest_host_checks::{blob, first_word, quote, require, run, sha256, Finished, Json, Result, GUEST_LIMIT};
use std::collections::BTreeSet;
use std::ffi::OsString;
use std::path::Path;
use std::process::Command;

const FIXTURES: &str = "tests/fixtures/inline-task-net-parity";

#[derive(Debug, PartialEq)]
enum Outcome { Returns(i64), Refused(String) }

fn outcome(case: &Json) -> Result<Outcome> {
    match (case.find("expected"), case.find("refused")) {
        (Some(value), None) => Ok(Outcome::Returns(value.int()?)),
        (None, Some(code)) => {
            let code = code.text()?;
            require(code.starts_with("E_"), || format!("not an error code: {code}"))?;
            Ok(Outcome::Refused(code.into()))
        }
        _ => Err("a case needs exactly one of expected and refused".into()),
    }
}

fn passed(outcome: &Outcome, check: &Finished, run: &Finished) -> bool {
    match outcome {
        Outcome::Returns(expected) => check.exit == Some(0) && run.exit.map(i64::from) == Some(*expected)
            && run.stdout.trim_ascii().is_empty(),
        // The program must not start either: checking and running give the same refusal.
        Outcome::Refused(code) => [check, run].iter().all(|done| done.exit == Some(1)
            && done.stdout.trim_ascii().is_empty() && done.err_text().contains(&format!("{code}:"))),
    }
}

fn describe(done: &Finished) -> String {
    format!("{{\"exit\": {}, \"stdout\": {}, \"stderr\": {}}}",
        done.exit.map_or("null".into(), |exit| exit.to_string()),
        quote(String::from_utf8_lossy(&done.stdout).trim()), quote(&done.err_text()))
}

fn check(mode: &str) -> Result<()> {
    let head = std::env::var("EXPECTED_HEAD").map_err(|_| "EXPECTED_HEAD is not set")?;
    require(first_word("git", &["rev-parse", "HEAD"])? == head, || "Wrong checkout".into())?;
    let manifest = std::fs::read_to_string(Path::new(FIXTURES).join("manifest.json")).map_err(|problem| problem.to_string())?;
    let manifest = Json::parse(&manifest)?;
    let cases = manifest.get("cases")?.list()?;
    let names = cases.iter().map(|case| case.get("name")?.text()).collect::<Result<BTreeSet<_>>>()?;
    require(!cases.is_empty() && names.len() == cases.len(), || "Missing or duplicated case".into())?;

    let (entry, program, first): (&str, OsString, Vec<OsString>) = match mode {
        "jvm" => {
            let classpath = std::fs::read_to_string("target/conformance-classpath.txt").map_err(|problem| problem.to_string())?;
            ("target/classes/dev/oreslang/launcher/OresMain.class", "java".into(),
             ["-XX:+UnlockExperimentalVMOptions", "-XX:+EnableJVMCI", "--sun-misc-unsafe-memory-access=allow",
              "--enable-native-access=ALL-UNNAMED", "-cp", &format!("target/classes:{}", classpath.trim()),
              "dev.oreslang.launcher.OresMain"].map(OsString::from).to_vec())
        }
        "native" => ("target/ores-aot", "target/ores-aot".into(), vec![]),
        _ => return Err("Unknown mode".into()),
    };
    let found = std::fs::symlink_metadata(entry).map_err(|problem| format!("{entry}: {problem}"))?;
    require(found.is_file(), || "Missing actual compiler entrypoint".into())?;
    let digest = sha256(Path::new(entry))?;

    let mut failed = Vec::new();
    for case in cases {
        let name = case.get("name")?.text()?;
        let source = Path::new(FIXTURES).join(format!("{name}.atto"));
        let regular = std::fs::symlink_metadata(&source).is_ok_and(|found| found.is_file());
        require(regular && blob(&source)? == case.get("blob")?.text()?, || format!("Fixture drift: {name}"))?;
        let outcome = outcome(case).map_err(|problem| format!("{name}: {problem}"))?;
        let invoke = |flags: &[&str]| run(Command::new(&program).args(&first).args(flags).arg(&source), GUEST_LIMIT);
        let checked = invoke(&["--no-prompt", "--check"])?;
        let ran = invoke(&["--no-prompt"])?;
        let ok = passed(&outcome, &checked, &ran);
        if !ok { failed.push(name); }
        println!("{{\"case\": {}, \"head\": {}, \"mode\": {}, \"platform\": {}, \"entry_sha256\": {}, \"expected\": {}, \"check\": {}, \"run\": {}, \"passed\": {ok}}}",
            quote(name), quote(&head), quote(mode), quote(&format!("{}-{}", std::env::consts::OS, std::env::consts::ARCH)),
            quote(&digest), quote(&format!("{outcome:?}")), describe(&checked), describe(&ran));
    }
    require(failed.is_empty(), || failed.join(", "))?;
    println!("INLINE_TASK_PARITY_PASS {} cases", cases.len());
    Ok(())
}

fn main() -> std::process::ExitCode {
    let arguments: Vec<String> = std::env::args().skip(1).collect();
    let [mode] = arguments.as_slice() else {
        eprintln!("usage: inline-task-net-parity <jvm|native>");
        return 2.into();
    };
    match check(mode) {
        Ok(()) => 0.into(),
        Err(problem) => { eprintln!("INLINE_TASK_PARITY_FAILED: {problem}"); 1.into() }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn done(exit: i32, stdout: &str, stderr: &str) -> Finished {
        Finished { exit: Some(exit), stdout: stdout.into(), stderr: stderr.into() }
    }

    #[test]
    fn a_case_has_exactly_one_outcome() {
        let read = |text: &str| outcome(&Json::parse(text).unwrap());
        assert_eq!(read(r#"{"expected": 42}"#).unwrap(), Outcome::Returns(42));
        assert_eq!(read(r#"{"refused": "E_IF_EFFECT"}"#).unwrap(), Outcome::Refused("E_IF_EFFECT".into()));
        assert!(read("{}").is_err());
        assert!(read(r#"{"expected": 42, "refused": "E_IF_EFFECT"}"#).is_err());
        assert!(read(r#"{"refused": ""}"#).is_err());
    }

    #[test]
    fn a_refused_guest_must_be_refused_by_both_commands() {
        let expected = Outcome::Refused("E_IF_EFFECT".into());
        let refusal = || done(1, "", "x.atto:1:1: error: E_IF_EFFECT: use an if statement");
        assert!(passed(&expected, &refusal(), &refusal()));
        assert!(!passed(&expected, &refusal(), &done(42, "", "")));
        assert!(!passed(&expected, &done(0, "", ""), &refusal()));
        assert!(!passed(&expected, &refusal(), &done(1, "", "E_OTHER: no")));
    }

    #[test]
    fn a_running_guest_needs_its_exact_result() {
        let expected = Outcome::Returns(42);
        assert!(passed(&expected, &done(0, "", ""), &done(42, "", "a warning")));
        assert!(!passed(&expected, &done(1, "", ""), &done(42, "", "")));
        assert!(!passed(&expected, &done(0, "", ""), &done(41, "", "")));
        assert!(!passed(&expected, &done(0, "", ""), &done(42, "text", "")));
    }
}
