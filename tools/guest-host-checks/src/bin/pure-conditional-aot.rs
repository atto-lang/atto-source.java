//! Compiles the conditional guests of this checkout to Java and C11, runs them, and compares
//! every result with an oracle of its own: `pure-conditional-aot`, from the repository root.
//! `CC` names the C compiler (default `gcc`).
#![forbid(unsafe_code)]

use guest_host_checks::{require, run, Finished, Result, GUEST_LIMIT};
use std::ffi::{OsStr, OsString};
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Duration;

const PROBES: [&str; 2] = ["PureConditionalProbe", "PureConditionalAotProbe"];
const GUESTS: usize = 16;
const INPUTS: std::ops::RangeInclusive<i64> = -12..=20;
const WORKERS: usize = 4;
const BUILD_LIMIT: Duration = Duration::from_secs(600);
const JAVAC: [&str; 5] = ["-XX:TieredStopAtLevel=1", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-proc:none", "-classpath"];

const RUNNER: &str = r#"
public class Runner {
    public static void main(String[] args) {
        for (String arg : args) {
            try { System.out.println(AttoGuest.run(Long.parseLong(arg))); }
            catch (ArithmeticException overflow) { System.out.println("overflow"); }
        }
    }
}
"#;
const C_MAIN: &str = r#"
int main(int argc, char **argv) {
    if (argc != 2) return 2;
    printf("%" PRId64 "\n", atto_guest(strtoll(argv[1], NULL, 10)));
    return 0;
}
"#;

/// What guest `index` gives for `x`, worked out without the compiler. None is a checked overflow.
fn expected(index: usize, x: i64) -> Option<i64> {
    let max = i64::MAX;
    Some(match index {
        0 => if x > 10 { 2 * x + 1 } else if x > 0 { x } else { 0 },
        1 => if x == 0 { 42 } else if x * x > 99 { 7 } else { 3 },
        2 => if x > 2 { 8 } else if x > 0 { 7 } else { 6 },
        3 => (x + 1) * (if x > 0 { x + 2 } else { x - 2 }) + 3,
        4 => if x == 0 { 42 } else if x > 0 { return None } else { 7 },
        5 => if x == 1 { 42 } else { i64::from(x.checked_add(max)? > 0) },
        6 => if x > 0 { x + 1 } else { x - 1 },
        7 => 42,
        8 => if x > 0 { 1 } else { 2 },
        9 => if x > 0 { 3 } else { 5 },
        10 => if x <= 0 { 8 } else if x > 2 { 9 } else { 7 },
        11 => if x != 1 { 10 } else { 11 },
        12 => if x > 0 { 2 * x + 1 } else { 4 * x },
        13 => if x > 2 { 10 * x + 3 } else { 30 + x },
        14 => if x == 2 { 42 } else { x.checked_add(max)? },
        15 => if x == 0 { 5 } else { x.max(0) + 1 },
        _ => return None,
    })
}

/// A C guest prints its result, or reports the overflow with status 70 and nothing else.
fn c_result_is(done: &Finished, want: Option<i64>) -> bool {
    match want {
        Some(value) => done.exit == Some(0) && done.stdout == format!("{value}\n").as_bytes() && done.stderr.is_empty(),
        None => done.exit == Some(70) && done.stdout.is_empty() && done.stderr == b"ORES_I64_OVERFLOW\n",
    }
}

fn io<T>(what: std::io::Result<T>) -> Result<T> { what.map_err(|problem| problem.to_string()) }

fn succeed<S: AsRef<OsStr>>(program: &str, arguments: &[S], limit: Duration) -> Result<Finished> {
    let done = run(Command::new(program).args(arguments), limit)?;
    require(done.exit == Some(0), || format!("{program} failed: {}", done.show()))?;
    Ok(done)
}

fn words(list: &[&dyn AsRef<OsStr>]) -> Vec<OsString> { list.iter().map(|word| word.as_ref().to_os_string()).collect() }

fn prepend(file: &Path, line: &str) -> Result<()> {
    let text = io(fs::read_to_string(file))?;
    io(fs::write(file, format!("{line}\n{text}")))
}

/// Writes the guests with the compiler of this checkout and packs the Java ones into a jar.
fn build(root: &Path) -> Result<PathBuf> {
    let classes = root.join("classes");
    io(fs::create_dir(&classes))?;
    // Only the two probes see the compiler and its dependencies. What they write is compiled
    // separately and runs with java.base alone, so it cannot fall back to the interpreter.
    let dependencies = root.join("dependencies");
    succeed("mvn", &words(&[&"-B", &"-ntp", &"-Dmaven.test.skip=true", &"compile", &"dependency:build-classpath",
        &format!("-Dmdep.outputFile={}", dependencies.display())]), BUILD_LIMIT)?;
    let host = format!("{}:target/classes:{}", classes.display(), io(fs::read_to_string(&dependencies))?.trim());
    let mut javac = words(&JAVAC.each_ref().map(|word| word as &dyn AsRef<OsStr>));
    javac.extend(words(&[&host, &"-d", &classes]));
    javac.extend(PROBES.map(|name| format!("src/test/java/dev/oreslang/{name}.java").into()));
    succeed("java", &javac, BUILD_LIMIT)?;
    for name in PROBES {
        succeed("java", &words(&[&"-cp", &host, &format!("dev.oreslang.{name}"), &root]), BUILD_LIMIT)?;
    }

    let mut sources = Vec::new();
    for index in 0..GUESTS {
        let directory = root.join(index.to_string());
        let guest = directory.join("AttoGuest.java");
        prepend(&guest, &format!("package g{index};"))?;
        let runner = directory.join("Runner.java");
        io(fs::write(&runner, format!("package g{index};\n{RUNNER}")))?;
        sources.extend([guest.into_os_string(), runner.into_os_string()]);
        let mut c = io(fs::OpenOptions::new().append(true).open(directory.join("guest.c")))?;
        io(c.write_all(C_MAIN.as_bytes()))?;
    }
    let guests = root.join("guests");
    io(fs::create_dir(&guests))?;
    let mut javac = words(&JAVAC.each_ref().map(|word| word as &dyn AsRef<OsStr>));
    javac.extend(words(&[&guests, &"-sourcepath", &guests, &"--limit-modules", &"java.base", &"-d", &guests]));
    javac.extend(sources);
    succeed("java", &javac, BUILD_LIMIT)?;
    let jar = root.join("direct-guests.jar");
    succeed("jar", &words(&[&"--create", &"--file", &jar, &"-C", &guests, &"."]), BUILD_LIMIT)?;
    Ok(jar)
}

/// Returns how many results of the Java guest and of the C guest were compared.
fn check(root: &Path, jar: &Path, index: usize) -> Result<(usize, usize)> {
    let oracle: Vec<_> = INPUTS.map(|x| (x, expected(index, x))).collect();
    let mut java = words(&[&"--limit-modules", &"java.base", &"-cp", &jar, &format!("g{index}.Runner")]);
    java.extend(INPUTS.map(|x| x.to_string().into()));
    let done = succeed("java", &java, GUEST_LIMIT)?;
    let want: String = oracle.iter().map(|(_, value)| value.map_or("overflow\n".into(), |value| format!("{value}\n"))).collect();
    require(done.stdout == want.as_bytes(), || format!("guest {index} on the JVM: {}\nexpected {want:?}", done.show()))?;

    let compiler = std::env::var("CC").unwrap_or_else(|_| "gcc".into());
    let directory = root.join(index.to_string());
    let mut compared = 0;
    for level in ["-O1", "-O2"] {
        let binary = directory.join(format!("guest{level}"));
        succeed(&compiler, &words(&[&"-std=c11", &"-Wall", &"-Wextra", &"-Werror", &"-fsanitize=undefined",
            &"-fno-sanitize-recover=all", &level, &directory.join("guest.c"), &"-o", &binary]), GUEST_LIMIT)?;
        for &(x, value) in &oracle {
            let done = run(Command::new(&binary).arg(x.to_string()), Duration::from_secs(5))?;
            require(c_result_is(&done, value), || format!("guest {index} in C {level} for {x}: {}, expected {value:?}", done.show()))?;
            compared += 1;
        }
    }
    Ok((oracle.len(), compared))
}

fn qualify(root: &Path) -> Result<()> {
    let jar = build(root)?;
    let next = AtomicUsize::new(0);
    let results: Vec<Result<(usize, usize)>> = std::thread::scope(|scope| {
        let workers: Vec<_> = (0..WORKERS).map(|_| scope.spawn(|| {
            let mut all = Vec::new();
            loop {
                let index = next.fetch_add(1, Ordering::Relaxed);
                if index >= GUESTS { return all; }
                all.push(check(root, &jar, index));
            }
        })).collect();
        workers.into_iter().flat_map(|worker| worker.join().unwrap_or_else(|_| vec![Err("a worker failed".into())])).collect()
    });
    let (mut java, mut c) = (0, 0);
    for result in results {
        let (one, two) = result?;
        java += one;
        c += two;
    }
    require((java, c) == (528, 1056), || format!("compared {java} Java and {c} C results"))?;
    println!("backend=java mode=direct-jar passed={java}; auxiliary C11 UBSan passed={c}");
    Ok(())
}

fn main() -> std::process::ExitCode {
    let root = std::env::temp_dir().join(format!("atto-pure-conditional-{}", std::process::id()));
    let result = io(fs::create_dir(&root)).and_then(|_| {
        let checked = qualify(&root);
        let _ = fs::remove_dir_all(&root);
        checked
    });
    match result {
        Ok(()) => 0.into(),
        Err(problem) => { eprintln!("PURE_CONDITIONAL_FAILED: {problem}"); 1.into() }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_oracle_knows_every_guest_and_where_it_overflows() {
        assert!((0..GUESTS).all(|index| expected(index, 0).is_some()));
        let overflows = |index| INPUTS.filter(|&x| expected(index, x).is_none()).count();
        assert_eq!((0..GUESTS).map(overflows).collect::<Vec<_>>(), [0, 0, 0, 0, 20, 19, 0, 0, 0, 0, 0, 0, 0, 0, 19, 0]);
        assert_eq!(expected(14, -12), Some(i64::MAX - 12));
        assert_eq!(expected(3, -2), Some(7));
    }

    #[test]
    fn a_c_result_needs_its_status_and_no_other_output() {
        let done = |exit, stdout: &str, stderr: &str| Finished { exit: Some(exit), stdout: stdout.into(), stderr: stderr.into() };
        assert!(c_result_is(&done(0, "7\n", ""), Some(7)));
        assert!(c_result_is(&done(70, "", "ORES_I64_OVERFLOW\n"), None));
        for wrong in [done(0, "8\n", ""), done(1, "7\n", ""), done(0, "7\n", "x"), done(70, "", "ORES_I64_OVERFLOW\n")] {
            assert!(!c_result_is(&wrong, Some(7)));
        }
        assert!(!c_result_is(&done(70, "7\n", "ORES_I64_OVERFLOW\n"), None));
    }
}
