// Offline JVM backend. Build with the pinned, shared reactive frontend.
#![allow(dead_code)]
mod diag;
mod lexer;
mod reactive_plan;
use reactive_plan::Op::*;
use std::io::{Read, Write};
type Result<T> = std::result::Result<T, &'static str>;
fn word(out: &mut Vec<u8>, n: u16) {
    out.extend(n.to_be_bytes())
}
fn ins(out: &mut Vec<u8>, opcode: u8, n: u16) {
    out.push(opcode);
    word(out, n)
}
fn utf(pool: &mut Vec<u8>, s: &str) {
    ins(pool, 1, s.len() as u16);
    pool.extend(s.as_bytes())
}
fn member(pool: &mut Vec<u8>, tag: u8, class: u16, pair: u16) {
    ins(pool, tag, class);
    word(pool, pair)
}
fn method(out: &mut Vec<u8>, name: u16, desc: u16, locals: u16, code: &[u8]) -> Result<()> {
    if code.len() > 65535 {
        return Err("JVM method size limit");
    }
    for n in [9, name, desc, 1, 3] {
        word(out, n)
    }
    out.extend((code.len() as u32 + 12).to_be_bytes());
    word(out, 4);
    word(out, locals);
    out.extend((code.len() as u32).to_be_bytes());
    out.extend(code);
    out.extend([0; 4]); // no exception table or nested attributes
    Ok(())
}
// Each long occupies two locals. Sources 0..64, demand flags 64..128,
// previous observed values 128..192. All storage is invocation-local.
fn local(code: &mut Vec<u8>, op: u8, s: usize) -> Result<()> {
    if s >= 192 {
        return Err("invalid slot");
    }
    code.push(0xc4);
    ins(code, op, (2 * s) as u16);
    Ok(())
}
fn load(c: &mut Vec<u8>, s: usize) -> Result<()> {
    local(c, 0x16, s)
}
fn store(c: &mut Vec<u8>, s: usize) -> Result<()> {
    local(c, 0x37, s)
}
fn branch(c: &mut Vec<u8>, op: u8) -> usize {
    let pos = c.len();
    ins(c, op, 0);
    pos
}
fn patch(c: &mut [u8], pos: usize) -> Result<()> {
    let offset = i16::try_from(c.len() - pos).map_err(|_| "JVM branch size limit")?;
    c[pos + 1..pos + 3].copy_from_slice(&offset.to_be_bytes());
    Ok(())
}
fn emit(src: &str) -> Result<Vec<u8>> {
    let ops = reactive_plan::parse(src)?;
    let mut pool = Vec::new();
    utf(&mut pool, "ReactiveGuest");
    ins(&mut pool, 7, 1);
    utf(&mut pool, "Code");
    utf(&mut pool, "java/lang/Object");
    ins(&mut pool, 7, 4);
    utf(&mut pool, "run");
    utf(&mut pool, "()J");
    member(&mut pool, 12, 6, 7);
    member(&mut pool, 10, 2, 8);
    utf(&mut pool, "java/lang/Math");
    ins(&mut pool, 7, 10);
    utf(&mut pool, "(JJ)J");
    utf(&mut pool, "addExact");
    utf(&mut pool, "multiplyExact");
    member(&mut pool, 12, 13, 12);
    member(&mut pool, 12, 14, 12);
    member(&mut pool, 10, 11, 15);
    member(&mut pool, 10, 11, 16);
    utf(&mut pool, "main");
    utf(&mut pool, "([Ljava/lang/String;)V");
    utf(&mut pool, "java/lang/System");
    ins(&mut pool, 7, 21);
    utf(&mut pool, "out");
    utf(&mut pool, "Ljava/io/PrintStream;");
    member(&mut pool, 12, 23, 24);
    member(&mut pool, 9, 22, 25);
    utf(&mut pool, "java/io/PrintStream");
    ins(&mut pool, 7, 27);
    utf(&mut pool, "println");
    utf(&mut pool, "(J)V");
    member(&mut pool, 12, 29, 30);
    member(&mut pool, 10, 28, 31);
    let mut next = 33u16;
    let mut literal = |c: &mut Vec<u8>, v: i64| -> Result<()> {
        ins(c, 0x14, next);
        pool.push(5);
        pool.extend(v.to_be_bytes());
        next = next.checked_add(2).ok_or("constant pool limit")?;
        Ok(())
    };
    let mut code = Vec::new();
    let c = &mut code;
    let mut guards = Vec::new();
    for op in ops {
        match op {
            Cell(d, v) | Assign(d, v) => {
                literal(c, v)?;
                store(c, d)?
            }
            Product(d, s, k) | Offset(d, s, k) | Increase(d @ s, k) => {
                load(c, s)?;
                literal(c, k)?;
                ins(c, 0xb8, if matches!(op, Product(..)) { 18 } else { 17 });
                store(c, d)?
            }
            Sum(d, a, b) => {
                load(c, a)?;
                load(c, b)?;
                ins(c, 0xb8, 17);
                store(c, d)?
            }
            Equal(d, s, k) => {
                load(c, s)?;
                literal(c, k)?;
                c.push(0x94);
                let no = branch(c, 0x9a);
                c.push(0x0a);
                let end = branch(c, 0xa7);
                patch(c, no)?;
                c.push(0x09);
                patch(c, end)?;
                store(c, d)?
            }
            If(s, flag) => {
                load(c, s)?;
                c.extend([0x09, 0x94]);
                guards.push(branch(c, if flag { 0x99 } else { 0x9a }))
            }
            EndIf => patch(c, guards.pop().ok_or("unmatched guard")?)?,
            Choose(d, f, a, b) => {
                load(c, f)?;
                c.extend([0x09, 0x94]);
                let no = branch(c, 0x99);
                load(c, a)?;
                let end = branch(c, 0xa7);
                patch(c, no)?;
                load(c, b)?;
                patch(c, end)?;
                store(c, d)?
            }
            Observe(s, d) | Notify(s, d) => {
                let previous = 128 + d;
                let skip = if matches!(op, Notify(..)) {
                    load(c, s)?;
                    load(c, previous)?;
                    c.push(0x94);
                    Some(branch(c, 0x99))
                } else {
                    None
                };
                load(c, s)?;
                c.push(0x5c);
                store(c, d)?;
                store(c, previous)?;
                if let Some(pos) = skip {
                    patch(c, pos)?
                }
            }
            Return(s) => {
                load(c, s)?;
                c.push(0xad)
            }
        }
    }
    if !guards.is_empty() {
        return Err("unclosed guard");
    }
    // Class version 49 uses verifier inference at forward branches.
    let mut out = vec![0xca, 0xfe, 0xba, 0xbe, 0, 0, 0, 49];
    word(&mut out, next);
    out.extend(pool);
    for n in [0x31, 2, 5, 0, 0, 2] {
        word(&mut out, n)
    }
    method(&mut out, 6, 7, 384, &code)?;
    method(
        &mut out,
        19,
        20,
        1,
        &[0xb2, 0, 26, 0xb8, 0, 9, 0xb6, 0, 32, 0xb1],
    )?;
    word(&mut out, 0);
    Ok(out)
}
fn compile() -> Result<()> {
    let mut src = String::new();
    std::io::stdin()
        .take(65537)
        .read_to_string(&mut src)
        .map_err(|_| "invalid source")?;
    if src.len() > 65536 {
        return Err("source limit");
    }
    let class = emit(&src)?;
    std::io::stdout()
        .lock()
        .write_all(&class)
        .map_err(|_| "output failed")
}
fn main() {
    if let Err(e) = compile() {
        eprintln!("E_REACTIVE_INT: {e}");
        std::process::exit(2)
    }
}
