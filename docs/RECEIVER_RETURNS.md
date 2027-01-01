# Methods that return `this`

`: this` promises the object the method was called on. `: self` promises only an
object of the receiver's type.

```atto
define class Counter as
  pub let int n;
  pub mtd add(int by): this { self.n = self.n + by; return self; }
end

pub fnc main(): int {
  const mut c = new Counter(4);
  c.add(1).add(2);
  return c.n;             // 7
}
```

**Returns.** Each `return` must be the receiver, a call on the receiver to
another `: this` method, or a condition whose two arms are. Everything else is
refused with `E_RETURN_THIS`, including a local name for the receiver.

**Callers.** `c.add(1)` stands for `c`:

- A chain may write only if `c` may be written.
- Passing the result to a function lends `c`.
- Binding, returning or taking the result uses up `c`, as it would for `c` itself.

**Overrides.** An override of a `: this` method, and an implementation of a
`: this` interface method, must also return `: this`. Where `: self` is asked
for, `: this` is accepted.

**Not supported.** Free and static functions, actors, methods that can wait, and
generated proxies. `this` is a whole result type: `Option<this>` is not a type.
