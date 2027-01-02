# Integer startup values for Java source actors

Use a declaration-local schema to name the values a child needs. The caller evaluates the expressions once in written order. A subsequent change to the caller's local variable cannot change the admitted child.

```atto
let int step = 2;
val worker = spawn Worker() with {
    supervisor = workers;
    init { step = step; seed = 40; }
};
set step <- 9;
await worker.get_ready();
```

The actor accepts an immutable snapshot. Each instance decides what to retain in its own state.

```atto
define actor Worker as
  init { int seed; int step; }
  state { let int count; }

  on_start(): void {
    const data = self.take_init();
    self.handle_state(critical-write |s| -> { s.count = data.seed + data.step; });
    return;
  }

  receive(ActorMail<String> mail): void {
    self.send(self.handle_state(critical-read |s| -> s.count));
    self.end();
    return;
  }
end
```

See the [complete guest program](../src/test/resources/actor-init/snapshot.atto). The two workers reply with 42 and 49. The startup record does not become an implicit actor field. This profile supports one unconditional immutable binding as the first statement in synchronous `on_start()`. A helper, task, receive handler or second call cannot consume the slot.

## Restarting a named child

A restart uses both the original immutable startup values and the last committed actor state. The new incarnation runs `on_start` with a fresh binding to the original inputs. It then restores the committed values before handling mail. Caller expressions never run again. The message that failed is discarded. Unstarted messages keep their order.

For example, a counter initialized to 40 commits a message adding 4. If the next message updates the counter and fails before commit, the next incarnation resumes at 44. Adding 2 returns 46. A completely new spawn with the original inputs starts at 40.

For a program actor, keep using the reference returned by `spawn`. For a child managed through `SupervisorStrategy.ChildSpec.source`, send through `Children.instance` to keep the same address across replacements. Use `Children.current` to observe one incarnation's readiness, output and termination.

## Limits

- Local trusted ordinary and private source actors, up to 256 required integer inputs. No positional mix, implicit defaults, base classes, generics, untrusted actors or transport actors. Existing scheduling and resource requests remain gated.
- The example explicitly selects the built-in workers supervisor. Set `ATTO_REQUIRE_EXPLICIT_SUPERVISOR=1` to require an explicit selection in source. The shared fixture omits it to isolate startup behavior. Parent configuration crosses only through an explicit expression or named inheritance.
- Program actors retain one charged snapshot for their lifetime. A host supervisor retains one snapshot per named child. Each child takes a separate temporary slot during startup. Each input costs eight logical bytes.
- Restartable named children admitted through `SupervisorStrategy.ChildSpec.source` currently require integer state. The supervisor reserves another eight logical bytes per state field for its committed copy. A code migration must fit that reservation. Counts exclude JVM object overhead. Cross-backend image identity is unavailable for this profile.

## Read-only actor configuration

Declare required config separately from startup inputs. A parent that declares
a String field named label can supply it to a child with the same declaration.

```atto
val child = spawn Child() with {
  inherit { label; }
  config { trace = true; step = 2; }
  init { seed = 40; }
};
```

The child reads `self.config.label` during startup and subsequent receives.
The child can pass it on explicitly. The parent cannot change it later.
Undeclared, missing, repeated or differently typed keys fail before execution.
An actor without a parent config cannot use `inherit`. Mutable actor state
continues to use guarded access. A replacement sees the original copied values.

The combined input snapshot holds at most 256 words. An int or bool config
value uses one word. A String needs one length word plus one per four UTF-16
code units, rounded up. Init remains integer-only. See the
[complete example](../src/test/resources/actor-init/config.atto).

## Verification

Run `mvn -Dtest=ActorInitTest,ActorInitRestartTest,ProgramActorRestartTest,SupervisorStrategyTest,ExplicitSourceWorkersGuestTest test`. The [startup tests](../src/test/java/dev/oreslang/runtime/ActorInitRestartTest.java) exercise a program actor and a supervised source child through the [Chapter 18 lifecycle](https://github.com/atto-lang/atto-spec/blob/main/spec/18-runtime-guarantees.md).
