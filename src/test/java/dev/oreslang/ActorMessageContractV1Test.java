package dev.oreslang;

import dev.oreslang.ast.Ast;
import dev.oreslang.ast.AnnotationExpander;
import dev.oreslang.parser.Parser;
import dev.oreslang.types.TypeChecker;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Stage 1: executable receives checking, parsed but denied sends effects. */
final class ActorMessageContractV1Test {
    private static Ast.ClassDecl actor(String declaration) {
        return (Ast.ClassDecl) Parser.parse(declaration)
                .modules().getFirst().declarations().getFirst();
    }

    @Test void receivesHeaderIsTypedAgainstExistingMailbox() {
        String source = """
                define actor Worker receives String as
                  receive(ActorMail<String> mail): void { return; }
                end
                pub routine main(): void {
                  val worker = spawn Worker();
                  worker.send("ok");
                  return;
                }
                """;
        assertEquals("String", actor(source).actorMessageContract().receives().name());
        assertNull(actor(source).actorMessageContract().sends());
        assertDoesNotThrow(() -> TypeChecker.check(Parser.parse(source)));
    }

    @Test void sourceActorRefStillRejectsWrongPayload() {
        String source = """
                define actor Worker receives String as
                  receive(ActorMail<String> mail): void { return; }
                end
                pub routine main(): void {
                  val worker = spawn Worker();
                  worker.send(123);
                  return;
                }
                """;
        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(bad.getMessage().contains("mailbox value"), bad::getMessage);
    }

    @Test void declaredReceivesMustExactlyMatchHandler() {
        String source = """
                define actor Worker receives int as
                  receive(ActorMail<String> mail): void { return; }
                end
                """;
        assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
    }

    @Test void receivesCannotCreateMailboxWithoutHandler() {
        String source = "define actor Empty receives String as end";
        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(bad.getMessage().contains("receive(ActorMail<T>)"), bad::getMessage);
    }

    @Test void sendsIsPreservedInAstButFailsClosedUntilTransitiveEffectChecker() {
        String source = """
                define actor Router receives String sends int | bool as
                  receive(ActorMail<String> mail): void { self.relay(); return; }
                  relay(): void { return; }
                end
                """;
        Ast.ActorMessageContract contract = actor(source).actorMessageContract();
        assertNotNull(contract.receives());
        assertTrue(contract.sends().isUnion());
        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(source)));
        assertTrue(bad.getMessage().contains("ACTOR_SENDS_EFFECT_UNSUPPORTED"),
                bad::getMessage);
    }

    @Test void sendsBoundIsAdmittedWhenTheActorProvablySendsNothing() {
        // No send, spawn, channel write, parent or non-stdio call: the bound holds trivially.
        TypeChecker.check(Parser.parse("""
                define actor Router receives String sends int as
                  receive(ActorMail<String> mail): void { stdio.println("seen"); return; }
                end
                """));
    }

    @Test void headerOrderIsNotARecipientCount() {
        Ast.ActorMessageContract contract = actor("""
                define actor Router sends int receives String as end
                """).actorMessageContract();
        assertEquals("String", contract.receives().name());
        assertEquals("int", contract.sends().name());
    }

    @Test void duplicateClausesAreRejectedBeforeAnyLowering() {
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                "define actor Worker receives String receives int as end"));
        assertThrows(IllegalArgumentException.class, () -> Parser.parse(
                "define actor Worker sends String sends int as end"));
    }

    @Test void annotationsDoNotDiscardProtocolMetadata() {
        Ast.Program parsed = Parser.parse("""
                define actor Worker receives String as
                  receive(ActorMail<String> mail): void { return; }
                end
                """);
        Ast.Program expanded = AnnotationExpander.expand(parsed);
        Ast.ClassDecl before = (Ast.ClassDecl) parsed.modules().getFirst().declarations().getFirst();
        Ast.ClassDecl after = (Ast.ClassDecl) expanded.modules().getFirst().declarations().getFirst();
        assertEquals(before.actorMessageContract(), after.actorMessageContract());
    }

    @Test void ordinaryActorLegacyHeaderRemainsUnchanged() {
        Ast.ActorMessageContract absent = actor("define actor Worker as end")
                .actorMessageContract();
        assertFalse(absent.declared());
        assertNull(absent.receives());
        assertNull(absent.sends());
    }

    private static String fixture(String name) {
        try (var input = ActorMessageContractV1Test.class
                .getResourceAsStream("/actor-message-v1/" + name)) {
            assertNotNull(input, "missing portable .atto fixture: " + name);
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    @Test void multipleRecipientsKeepIndependentTypedMailboxContracts() {
        assertDoesNotThrow(() -> TypeChecker.check(
                Parser.parse(fixture("positive-multiple-recipients.atto"))));
    }

    @Test void wrongPayloadForOneRecipientCannotBeLaunderedThroughOtherRefs() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(
                        fixture("negative-wrong-downstream-payload.atto"))));
        assertTrue(failure.getMessage().contains("ActorRef.send mailbox value"),
                failure::getMessage);
    }

    @Test void explicitSendsIsDeniedEvenWithoutAVisibleOutboundCall() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(fixture("negative-unverified-sends.atto"))));
        assertTrue(failure.getMessage().contains("ACTOR_SENDS_EFFECT_UNSUPPORTED"),
                failure::getMessage);
    }

    @Test void controlOnlyNeverRequiresVerifiedControlRouting() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> TypeChecker.check(Parser.parse(fixture("negative-receives-never.atto"))));
        assertTrue(failure.getMessage().contains("ACTOR_RECEIVES_NEVER_UNSUPPORTED"),
                failure::getMessage);
    }

    @Test void canonicalBoolActorNegativeFixturesHaveStableDiagnostics() {
        String[][] cases = {
            {"02-receives-handler-mismatch.atto", "E_ACTOR_RECEIVES", "fe76f70ef141b7bba74254ecaf7708f881144f32"},
            {"03-sends-void-invalid.atto", "E_ACTOR_SEND_CONTRACT", "0f1637268858eeac654cccc7f0c925e4f9c88572"},
            {"04-duplicate-sends-clause.atto", "E_ACTOR_CONTRACT", "df6aa49bd474e95d7df5092cea4ff41236c286a6"}
        };
        for (String[] item : cases) {
            String source = fixture(item[0]);
            byte[] bytes = source.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try {
                var digest = java.security.MessageDigest.getInstance("SHA-1");
                digest.update(("blob " + bytes.length + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                assertEquals(item[2], java.util.HexFormat.of().formatHex(digest.digest(bytes)));
            } catch (java.security.NoSuchAlgorithmException failure) {
                throw new AssertionError(failure);
            }
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> TypeChecker.check(Parser.parse(source)));
            assertTrue(failure.getMessage().contains(item[1]), failure::getMessage);
        }
    }

    @Test void sendsVoidIsNotAnEmptyDataEffect() {
        var failure = assertThrows(IllegalArgumentException.class, () ->
                actor("define actor Router receives int sends void as end"));
        assertTrue(failure.getMessage().contains("E_ACTOR_SEND_CONTRACT"), failure::getMessage);
    }
}
