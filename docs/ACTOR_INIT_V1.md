# Integer startup values for Java source actors

Use a declaration-local schema to name the values a child needs. The caller evaluates the expressions once in written order. A subsequent change to the caller's local variable cannot change the admitted child.

```atto
let int step = 2;
val worker = spawn Worker() with {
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

## Limits

- Local trusted ordinary and private source actors, up to 256 required integer inputs. No positional mix, implicit defaults, base classes, generics, untrusted actors or transport actors. Existing scheduling and resource requests remain gated.
- Java uses its existing actor fields and spawn admission path. The explicit supervisor language amendment, guarded state proposal, inherited context and portable AOT layout remain separate work.
- Host code using `SupervisorStrategy.ChildSpec.source` can pass a map of integer startup inputs. The factory retains a snapshot and each incarnation initializes fresh state. Java accounts for eight logical bytes per input in each active startup slot and each direct supervisor recipe. This is payload accounting, excluding JVM object overhead. Cross-backend image identity is unavailable for this profile.

## Verification

Run `mvn -Dtest=ActorInitTest,ActorInitRestartTest,GroupedActorSpawnParserAdmissionTest test`. The fixtures in `src/test/resources/actor-init` follow the shared [conformance cases](https://github.com/atto-lang/atto-spec/pull/1182) for the [startup rule](https://github.com/atto-lang/atto-spec/pull/1181), except that they reach actor fields through `handle_state`, which every actor now has to do. The restart test uses a host supervisor and a linked Atto guest.
