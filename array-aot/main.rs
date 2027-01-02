//! Lower validated IR directly to static Java methods. Adapted from the
//! sibling Native AOT driver in atto-source.net, revision d689d421bfc6.
//! No guest identifiers, source fragments or serialized IR enter the output.
use atto_compiler::ast::{BinOp, Type};
use atto_compiler::check::{TE, TExpr, TStmt, TFunc, TProgram};
use std::collections::{BTreeMap, BTreeSet};
use std::fmt::Write;
use std::io::{Read as _, Write as _};
use std::path::Path;

type R<T> = Result<T, String>;
const LIMIT: usize = 8 << 20;

fn ty(t: Type) -> R<&'static str> {
    Ok(match t {
        Type::Int | Type::Class(_) | Type::OptionInt => "long",
        Type::Float => "double",
        Type::Bool => "boolean",
        Type::Void => "void",
        _ => return Err(format!("E_ARRAY_IR: unsupported type {t:?}")),
    })
}

#[derive(Default)]
struct Function {
    ir: String,
    serial: usize,
    calls: BTreeSet<u32>,
    loops: Vec<usize>,
}
impl Function {
    fn line(&mut self, s: impl std::fmt::Display) {
        writeln!(self.ir, "    {s}").unwrap();
    }
    fn id(&mut self) -> usize {
        self.serial += 1;
        self.serial
    }
    fn bind(&mut self, t: &str, value: String) -> String {
        let name = format!("t{}", self.id());
        self.line(format!("{t} {name} = {value};"));
        name
    }
    fn read(&mut self, t: &str, address: String) -> R<String> {
        let method = match t {
            "long" => "integer", "double" => "floating", "boolean" => "flag",
            _ => return Err("E_ARRAY_IR: field type".into()),
        };
        Ok(self.bind(t, format!("frame.{method}({address})")))
    }
    fn binary(&mut self, op: BinOp, a: &TE, b: &TE, t: &str) -> R<String> {
        use BinOp::*;
        if a.ty != b.ty { return Err("E_ARRAY_IR: mixed operands".into()); }
        let left = self.expr(a)?;
        let right = self.expr(b)?;
        let sign = match (a.ty, op) {
            (Type::Int, Add | Sub | Mul) => {
                let f = match op { Add => "addExact", Sub => "subtractExact", _ => "multiplyExact" };
                return Ok(self.bind(t, format!("Math.{f}({left}, {right})")));
            }
            (Type::Float, Add) => "+",
            (Type::Float, Sub) => "-",
            (Type::Float, Mul) => "*",
            (Type::Float, Div) => "/",
            (Type::Int | Type::Float | Type::Bool, Eq) => "==",
            (Type::Int | Type::Float | Type::Bool, Ne) => "!=",
            (Type::Int | Type::Float, Lt) => "<", (Type::Int | Type::Float, Le) => "<=",
            (Type::Int | Type::Float, Gt) => ">", (Type::Int | Type::Float, Ge) => ">=",
            (Type::Bool, And) | (Type::Int, BitAnd) => "&",
            (Type::Bool, Or) | (Type::Int, BitOr) => "|",
            (Type::Bool, Xor) | (Type::Int, BitXor) => "^",
            (Type::Int, Shl | AShr | LShr) => {
                let sign = match op { Shl => "<<", AShr => ">>", _ => ">>>" };
                self.line(format!("if ({right} < 0 || {right} >= 64) throw new Frame.Fault(8);"));
                return Ok(self.bind(t, format!("{left} {sign} (int){right}")));
            }
            _ => return Err(format!("E_ARRAY_IR: unsupported {op:?}")),
        };
        Ok(self.bind(t, format!("{left} {sign} {right}")))
    }

    // Materialize every operand before the next, including local reads.
    // Sequence can update locals and allocate, even within call arguments.
    fn expr(&mut self, e: &TE) -> R<String> {
        use TExpr::*;
        let t = ty(e.ty)?;
        Ok(match &e.e {
            I64(n) => format!("0x{:016X}L", *n as u64),
            F64(n) => format!("Double.longBitsToDouble(0x{:016X}L)", n.to_bits()),
            Bool(n) => n.to_string(),
            Local(i) => self.bind(t, format!("v{i}")),
            Bin(op, a, b) => self.binary(*op, a, b, t)?,
            Neg(a) => { let v=self.expr(a)?; self.bind(t, format!("Math.negateExact({v})")) }
            Not(a) => { let v=self.expr(a)?; self.bind(t, format!("!{v}")) }
            FNeg(a) => { let v=self.expr(a)?; self.bind(t, format!("-{v}")) }
            IntToFloat(a) => { let v=self.expr(a)?; self.bind(t, format!("(double){v}")) }
            Ternary(test, yes, no) => {
                let cond=self.expr(test)?;
                let result=self.bind(t,if t=="boolean" {"false".into()} else {"0".into()});
                self.line(format!("if ({cond}) {{"));
                let a=self.expr(yes)?;
                self.line(format!("{result} = {a};"));
                self.line("} else {");
                let b=self.expr(no)?;
                self.line(format!("{result} = {b};"));
                self.line("}");
                result
            }
            Sequence(before, tail) => { self.body(before)?; self.expr(tail)? }
            Call(i, args) => {
                self.calls.insert(*i);
                let mut s=format!("f{i}(frame");
                for arg in args { write!(s,", {}",self.expr(arg)?).unwrap(); }
                s.push(')');
                if t=="void" { self.line(format!("{s};")); String::new() }
                else { self.bind(t,s) }
            }
            Alloc(n) => self.bind(t,format!("frame.reserve({n})")),
            FieldGet { obj, offset } => {
                let a=self.expr(obj)?;
                self.read(t,format!("{a} + {offset}"))?
            }
            ArrayStorage { from, cells, grow, .. } => {
                let array=self.bind("long",format!("v{from}"));
                let size=self.expr(cells)?;
                self.bind(t,format!("frame.storage({array}, {size}, {grow})"))
            }
            ArrayCell { array, index, store } => {
                let address=self.bind("long",format!("frame.cell(v{array}, v{index})"));
                if let Some(arg)=store {
                    let x=self.expr(arg)?;
                    self.line(format!("frame.put({address}, {x});"));
                    String::new()
                } else { self.read(t,address)? }
            }
            AdtNew { tag, payload, .. } if e.ty==Type::OptionInt => {
                let address=self.bind("long","frame.reserve(16)".into());
                self.line(format!("frame.put({address}, {tag}L);"));
                if let Some(arg)=payload {
                    let v=self.expr(arg)?;
                    self.line(format!("frame.put({address} + 8, {v});"));
                }
                address
            }
            AdtIs { obj, tag } if obj.ty==Type::OptionInt => {
                let a=self.expr(obj)?;
                self.bind(t,format!("frame.integer({a}) == {tag}L"))
            }
            AdtPayload(obj) if obj.ty==Type::OptionInt => {
                let a=self.expr(obj)?;
                self.read(t,format!("{a} + 8"))?
            }
            _ => return Err("E_ARRAY_IR: unsupported expression".into()),
        })
    }

    // Synthetic joins can follow a terminating statement in typed IR.
    // Java's if-then reachability rule keeps those joins legal. javac
    // removes the constant condition without changing the control flow.
    fn body(&mut self, stmts: &[TStmt]) -> R<()> {
        for stmt in stmts {
            match stmt {
                TStmt::Set(i, arg) => {
                    let v=self.expr(arg)?;
                    self.line(format!("v{i} = {v};"));
                }
                TStmt::FieldSet { obj, offset, value, .. } => {
                    let a=self.expr(obj)?;
                    let v=self.expr(value)?;
                    self.line(format!("frame.put({a} + {offset}, {v});"));
                }
                TStmt::Expr(e) => { self.expr(e)?; }
                TStmt::Return(arg) => {
                    if let Some(e)=arg {
                        let v=self.expr(e)?;
                        self.line(format!("if (true) return {v};"));
                    } else { self.line("if (true) return;"); }
                }
                TStmt::If(arms, other) => {
                    let end=self.id();
                    self.line(format!("select{end}: {{"));
                    for (cond, body) in arms {
                        let c=self.expr(cond)?;
                        self.line(format!("if ({c}) {{"));
                        self.body(body)?;
                        self.line(format!("break select{end}; }}"));
                    }
                    if let Some(body)=other { self.body(body)?; }
                    self.line("}");
                }
                TStmt::Loop { cond, body, update } => {
                    let id=self.id();
                    self.line(format!("loop{id}: while (frame != null) {{"));
                    if let Some(c)=cond {
                        let b=self.expr(c)?;
                        self.line(format!("if (!{b}) break loop{id};"));
                    }
                    self.line(format!("step{id}: {{"));
                    self.loops.push(id);
                    self.body(body)?;
                    self.loops.pop();
                    self.line("}");
                    self.body(update)?;
                    self.line("}");
                }
                TStmt::Block(body) => self.body(body)?,
                TStmt::Continue | TStmt::Break => {
                    let id=self.loops.last().ok_or("E_ARRAY_IR: loop control")?;
                    let label=if matches!(stmt,TStmt::Continue) {"step"} else {"loop"};
                    self.line(format!("if (true) break {label}{id};"));
                }
                TStmt::Panic(code) => self.line(format!("if (true) throw new Frame.Fault({code});")),
                TStmt::Unreachable => self.line("if (true) throw new Frame.Fault(11);"),
                _ => return Err("E_ARRAY_IR: unsupported statement".into()),
            }
            if self.ir.len() > LIMIT { return Err("E_SOURCE_LIMIT: Java size".into()); }
        }
        Ok(())
    }

    fn emit(index: u32, f: &TFunc) -> R<Self> {
        let mut out=Self::default();
        if f.params.len()+f.locals.len()>1024 { return Err("E_ARRAY_IR: frame too large".into()); }
        // One slot for the frame, two slots per long or double.
        let units=1+f.params.iter().map(|t| if *t==Type::Bool {1} else {2}).sum::<usize>();
        if units>255 { return Err("E_ARRAY_IR: JVM argument slot limit".into()); }
        let ret=ty(f.ret)?;
        write!(out.ir, "  private static {ret} f{index}(Frame frame").unwrap();
        for (i,t) in f.params.iter().enumerate() {
            write!(out.ir, ", {} v{i}",ty(*t)?).unwrap();
        }
        out.ir.push_str(") {\n");
        for (i,t) in f.locals.iter().enumerate() {
            let zero=if *t==Type::Bool {"false"} else {"0"};
            out.line(format!("{} v{} = {zero};",ty(*t)?,i+f.params.len()));
        }
        out.body(&f.body)?;
        if ret!="void" { out.line("throw new Frame.Fault(11);"); }
        out.ir.push_str("  }\n");
        Ok(out)
    }
}

// Reject recursive calls and excessive depth even on a previously visited
// suffix of the graph. Emit only functions transitively reachable from main.
fn visit(p: &TProgram, i: u32, depth: usize, seen: &mut BTreeMap<u32, usize>, out: &mut String) -> R<usize> {
    if depth >= 64 { return Err("E_ARRAY_IR: maximum call depth".into()); }
    if let Some(&n) = seen.get(&i) {
        if n == 0 || n+depth > 64 { return Err("E_ARRAY_IR: recursive or deep call".into()); }
        return Ok(n);
    }
    seen.insert(i,0);
    let f = Function::emit(i, p.funcs.get(i as usize).ok_or("E_ARRAY_IR: invalid call")?)?;
    if out.len()+f.ir.len() > LIMIT { return Err("E_SOURCE_LIMIT: Java size".into()); }
    out.push_str(&f.ir);
    let mut length = 1;
    for j in f.calls { length = length.max(1+visit(p, j, depth+1, seen, out)?); }
    seen.insert(i, length);
    Ok(length)
}

fn compile(source: &str, unit: u32) -> R<String> {
    let p = atto_compiler::check_hosted_ir(source).map_err(|e| e.to_string())?;
    let entry = p.funcs.get(p.main as usize).ok_or("E_ARRAY_IR: missing entry")?;
    if !entry.params.is_empty() || entry.ret != Type::Int || !p.data.is_empty() || !p.heap {
        return Err("E_ARRAY_IR: expected closed hosted numeric array program with main(): int".into());
    }
    let mut out = format!(r#"// Generated by atto-java-array.
package dev.oreslang.fp64.dense;

final class Guest{unit} {{
  static int run(Frame frame, long budget, long[] output) {{
    if (frame == null || output == null || output.length < 1) return 3;
    try {{
      frame.begin(budget);
      long result = f{}(frame);
      output[0] = result;
      return 0;
    }} catch (Frame.Fault fault) {{ return fault.code; }}
      catch (ArithmeticException overflow) {{ return 1; }}
  }}
"#,p.main);
    visit(&p,p.main,0,&mut BTreeMap::new(),&mut out)?;
    out.push_str("}\n");
    Ok(out)
}

fn run() -> R<()> {
    let args: Vec<_> = std::env::args_os().collect();
    if args.len()!=4 || args[2]!="-o" || !Path::new(&args[1]).extension().is_some_and(|x|x=="atto")
        || !Path::new(&args[3]).extension().is_some_and(|x|x=="java") {
        return Err("usage: atto-java-array input.atto -o GuestN.java".into());
    }
    let mut source = String::new();
    std::fs::File::open(&args[1]).map_err(|e| e.to_string())?
        .take(atto_compiler::SOURCE_CAP as u64 + 1)
        .read_to_string(&mut source).map_err(|e| e.to_string())?;
    let unit = Path::new(&args[3]).file_stem().and_then(|v| v.to_str())
        .and_then(|v| v.strip_prefix("Guest")).and_then(|v| v.parse::<u32>().ok())
        .ok_or("E_ARRAY_IR: output must be GuestN.java with numeric N")?;
    let ir = compile(&source,unit)?;
    let mut file = std::fs::OpenOptions::new().write(true).create_new(true)
        .open(&args[3]).map_err(|e| e.to_string())?;
    if let Err(e) = file.write_all(ir.as_bytes()).and_then(|_|file.sync_all()) {
        drop(file);
        let _ = std::fs::remove_file(&args[3]);
        return Err(e.to_string());
    }
    Ok(())
}
fn main() {
    if let Err(message) = run() { eprintln!("{message}"); std::process::exit(1); }
}
