package dev.oreslang;
import dev.oreslang.compiler.PinnedNamespaceInventory;
import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
final class PinnedNamespaceInventoryTest {
    private static String hash(String s)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));}
    private static final String MANIFEST="schema_version = \"2\"\n[project]\nroot = \".\"\n[packages.checkout]\nfiles = [\"src/a.ores\",\"src/b.ores\",\"src/c.ores\"]\n";
    private static final Map<String,String> SOURCES=Map.of("src/a.ores","namespace billing; pub fnc a(): int { return 1; }","src/b.ores","namespace billing; pub fnc b(): int { return 2; }","src/c.ores","pub fnc c(): int { return 3; }");
    private static String consumer(Map<String,String> sources)throws Exception{
        var pin=new StringBuilder();for(var e:new TreeMap<>(sources).entrySet())pin.append(e.getKey()).append('\n').append(hash(e.getValue())).append('\n');
        return "schema_version = \"2\"\n[project]\nroot = \".\"\n[namespace_dependencies.checkout]\nmanifest = \"../checkout/.ores.pkg.toml\"\npackage = \"checkout\"\nmanifest_sha256 = \""+hash(MANIFEST)+"\"\nsources_sha256 = \""+hash(pin.toString())+"\"\n";
    }
    private static dev.oreslang.ast.Ast.ImportDecl selector(String ns){return Parser.parse("import namespace "+ns+" as p from 'checkout'; pub fnc main(): int { return 0; }").imports().getFirst();}
    @Test void selectsMultipleExactProvidersWithoutImplicitNamespace()throws Exception{
        var result=PinnedNamespaceInventory.admit(selector("billing"),consumer(SOURCES),MANIFEST,SOURCES);
        assertEquals(List.of("src/a.ores","src/b.ores"),result.providers().stream().map(PinnedNamespaceInventory.Provider::path).toList());
        assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.admit(selector("checkout"),consumer(SOURCES),MANIFEST,SOURCES));
        assertThrows(UnsupportedOperationException.class,()->result.providers().clear());
    }
    @Test void rejectsStalePinBeforeParsingAndUnlistedMembership()throws Exception{
        var changed=new HashMap<>(SOURCES);changed.put("src/a.ores","not valid source");
        var ex=assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.admit(selector("billing"),consumer(SOURCES),MANIFEST,changed));
        assertTrue(ex.getMessage().contains("source pin mismatch"));
        changed.put("src/injected.ores","pub fnc leak(): int { return 9; }");
        assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.admit(selector("billing"),consumer(SOURCES),MANIFEST,changed));
        assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.admit(selector("billing"),consumer(SOURCES),MANIFEST+"# modified",SOURCES));
    }
    @Test void rejectsDuplicateProviderEvenWithNewPin()throws Exception{
        var changed=new HashMap<>(SOURCES);changed.put("src/b.ores",SOURCES.get("src/a.ores"));
        assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.admit(selector("billing"),consumer(changed),MANIFEST,changed));
        System.out.println("JAVA_NAMESPACE_INVENTORY|multi-provider|pins|no-implicit-namespace|duplicates-denied");
    }

    private static final Map<String,String> ACTORS=Map.of(
            "src/a.ores","namespace billing; pub define actor Worker as worker;",
            "src/b.ores","namespace billing; pub mtd (Worker self) ping(): void { return; }",
            "src/c.ores","namespace other; pub fnc c(): int { return 3; }");
    private static PinnedNamespaceInventory.ReceiverAudit audit(Map<String,String> sources)throws Exception{
        return PinnedNamespaceInventory.auditActorReceivers(selector("billing"),consumer(sources),MANIFEST,sources);
    }
    @Test void pinnedActorAuditPreservesExactConstituentOriginsAndReceipt()throws Exception{
        var result=audit(ACTORS);
        assertEquals(hash(MANIFEST),result.manifestSha256());
        var pin=new StringBuilder();
        for(var e:new TreeMap<>(ACTORS).entrySet())pin.append(e.getKey()).append('\n').append(hash(e.getValue())).append('\n');
        assertEquals(hash(pin.toString()),result.sourceInventorySha256());
        assertEquals(1,result.bindings().size());
        var slot=result.bindings().keySet().iterator().next();
        assertEquals(result.snapshotIdentity(),slot.packageIdentity());
        assertEquals("billing",slot.namespace());
        assertEquals("Worker",slot.actor());
        assertEquals("ping",slot.name());
        var binding=result.bindings().get(slot);
        assertEquals("src/a.ores",binding.actorUnit());
        assertEquals("src/b.ores",binding.methodUnit());
        assertThrows(UnsupportedOperationException.class,()->result.bindings().clear());
        assertEquals(result.snapshotIdentity(),audit(new TreeMap<>(ACTORS)).snapshotIdentity());
    }
    @Test void foreignActorInUnselectedNamespaceCannotGrantPinnedReceiverAuthority()throws Exception{
        var changed=new HashMap<>(ACTORS);
        changed.put("src/a.ores","namespace other; pub define actor Worker as worker;");
        var ex=assertThrows(IllegalArgumentException.class,()->audit(changed));
        assertTrue(ex.getMessage().contains("EXTERNAL_RECEIVER_NAMESPACE_MISMATCH"),ex.getMessage());
    }
    @Test void changedPinnedActorSourceRevokesBindingAndStalePinFailsFirst()throws Exception{
        assertEquals(1,audit(ACTORS).bindings().size());
        var changed=new HashMap<>(ACTORS);
        changed.put("src/a.ores","namespace billing; pub fnc a(): int { return 1; }");
        var stale=assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.auditActorReceivers(
                selector("billing"),consumer(ACTORS),MANIFEST,changed));
        assertTrue(stale.getMessage().contains("source pin mismatch"),stale.getMessage());
        var fresh=assertThrows(IllegalArgumentException.class,()->audit(changed));
        assertTrue(fresh.getMessage().contains("has no nominal actor"),fresh.getMessage());
        assertEquals(1,audit(ACTORS).bindings().size());
    }
    @Test void unlistedAndMissingSourcesCannotContributePinnedActorProof()throws Exception{
        var changed=new HashMap<>(ACTORS);
        changed.remove("src/a.ores");
        changed.put("src/rogue.ores",ACTORS.get("src/a.ores"));
        assertThrows(IllegalArgumentException.class,()->audit(changed));
    }
    @Test void unnamedAndDerivedActorsCannotEnterPinnedWitness()throws Exception{
        for(String header:List.of("","use default namespace(1); ")){
            var changed=new HashMap<>(ACTORS);
            changed.put("src/a.ores",header+"pub define actor Worker as worker;");
            var error=assertThrows(IllegalArgumentException.class,()->audit(changed));
            assertTrue(error.getMessage().contains("namespace"),error.getMessage());
        }
    }
    @Test void ordinaryClassCannotImpersonatePinnedActor()throws Exception{
        var changed=new HashMap<>(ACTORS);
        changed.put("src/a.ores","namespace billing; define class Worker as end");
        var error=assertThrows(IllegalArgumentException.class,()->audit(changed));
        assertTrue(error.getMessage().contains("has no nominal actor"),error.getMessage());
    }
    @Test void snapshotIdentityChangesWhenVerifiedSourceChanges()throws Exception{
        var changed=new HashMap<>(ACTORS);
        changed.put("src/c.ores","namespace other; pub fnc c(): int { return 4; }");
        var before=audit(ACTORS);var after=audit(changed);
        assertNotEquals(before.sourceInventorySha256(),after.sourceInventorySha256());
        assertNotEquals(before.snapshotIdentity(),after.snapshotIdentity());
        assertEquals(before.manifestSha256(),after.manifestSha256());
    }

    private static final Map<String,String> CONTRACT_ACTORS=Map.of(
            "src/a.ores","namespace billing; declare pub actor Worker implements WorkerApi;",
            "src/b.ores","namespace billing; pub mtd (Worker self) ping(int y): int { return y; }",
            "src/c.ores","namespace billing; define pub contract WorkerApi for actor as mtd ping(int x): int; end");
    private static PinnedNamespaceInventory.ContractAudit contractAudit(Map<String,String> sources)throws Exception{
        return PinnedNamespaceInventory.auditActorContracts(selector("billing"),consumer(sources),MANIFEST,sources);
    }
    @Test void pinnedContractWitnessRetainsAllThreeOrigins()throws Exception{
        var receipt=contractAudit(CONTRACT_ACTORS);
        assertEquals(hash(MANIFEST),receipt.manifestSha256());
        assertEquals(1,receipt.signatures().actors().size());
        var key=receipt.signatures().actors().keySet().iterator().next();
        assertEquals(receipt.snapshotIdentity(),key.packageIdentity());
        var proof=receipt.signatures().actors().get(key).getFirst();
        assertEquals("src/a.ores",proof.actorUnit());
        assertEquals("src/b.ores",proof.methodUnit());
        assertEquals("src/c.ores",proof.contractUnit());
        assertEquals(receipt.snapshotIdentity(),contractAudit(new TreeMap<>(CONTRACT_ACTORS)).snapshotIdentity());
        assertThrows(IllegalArgumentException.class,()->audit(CONTRACT_ACTORS));
    }
    @Test void staleContractPinFailsBeforeSignatureValidation()throws Exception{
        var edited=new HashMap<>(CONTRACT_ACTORS);
        edited.put("src/c.ores",CONTRACT_ACTORS.get("src/c.ores").replace("int x","bool x"));
        var stale=assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.auditActorContracts(
                selector("billing"),consumer(CONTRACT_ACTORS),MANIFEST,edited));
        assertTrue(stale.getMessage().contains("source pin mismatch"),stale.getMessage());
        var fresh=assertThrows(IllegalArgumentException.class,()->contractAudit(edited));
        assertTrue(fresh.getMessage().contains("signature mismatch"),fresh.getMessage());
    }
    @Test void foreignAndUnnamedPinnedContractsCannotWitnessActor()throws Exception{
        for(String ns:List.of("namespace foreign; ","")){
            var edited=new HashMap<>(CONTRACT_ACTORS);
            edited.put("src/c.ores",CONTRACT_ACTORS.get("src/c.ores").replace("namespace billing; ",ns));
            var ex=assertThrows(IllegalArgumentException.class,()->contractAudit(edited));
            assertTrue(ex.getMessage().contains("missing local actor-only contract")
                    || ex.getMessage().contains("requires explicit namespace"),ex.getMessage());
        }
    }
    @Test void deletedPinnedContractRevokesWitness()throws Exception{
        var edited=new HashMap<>(CONTRACT_ACTORS);
        edited.put("src/c.ores","namespace billing; pub fnc unrelated(): int { return 1; }");
        var ex=assertThrows(IllegalArgumentException.class,()->contractAudit(edited));
        assertTrue(ex.getMessage().contains("missing local actor-only contract"),ex.getMessage());
        assertEquals(1,contractAudit(CONTRACT_ACTORS).signatures().actors().size());
    }
    @Test void completePinnedInventoryRejectsCaseAliasesBeforeAnyParseOrMemoReuse()throws Exception{
        var original=PinnedNamespaceInventory.prepare(selector("billing"),consumer(SOURCES),MANIFEST,SOURCES,null);
        var changed=Map.of("src/a.ores",SOURCES.get("src/a.ores"),
                "SRC/A.ores","intentionally malformed source",
                "src/c.ores",SOURCES.get("src/c.ores"));
        var manifest=MANIFEST.replace("src/b.ores","SRC/A.ores");
        var pins=consumer(changed).replace(hash(MANIFEST),hash(manifest));
        for(var memo:Arrays.asList(null,original.memo())){
            var ex=assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.prepare(
                    selector("billing"),pins,manifest,changed,memo));
            assertTrue(ex.getMessage().contains("case-insensitive inventory path collision"),ex.getMessage());
        }
        var again=PinnedNamespaceInventory.prepare(selector("billing"),consumer(SOURCES),MANIFEST,SOURCES,original.memo());
        assertEquals(3,again.reused());
        assertEquals(0,again.parsed());
    }

    private static final Map<String,String> INLINE_STATE=Map.of(
            "src/a.ores","namespace billing; pub define actor Worker as state { let int counter = 0; val bool ready = true; } end",
            "src/b.ores","namespace billing; pub fnc b(): int { return 2; }",
            "src/c.ores","namespace other; define actor Worker as state { let bool counter = false; } end");
    private static PinnedNamespaceInventory.InlineStateAudit stateAudit(Map<String,String> sources)throws Exception{
        return PinnedNamespaceInventory.auditInlineActorState(selector("billing"),consumer(sources),MANIFEST,sources);
    }
    @Test void pinnedInlineStateDerivesTypedSchemaFromCompleteSourceSet()throws Exception{
        var audit=stateAudit(INLINE_STATE);
        assertEquals(2,audit.state().schemas().size());
        var key=new dev.oreslang.types.ActorInlineStateWitness.Key(audit.snapshotIdentity(),"billing","Worker");
        var schema=audit.state().schemas().get(key);
        assertEquals("src/a.ores",schema.sourceUnit());
        assertEquals(List.of(new dev.oreslang.types.ActorInlineStateWitness.Slot("counter","int","let"),
                new dev.oreslang.types.ActorInlineStateWitness.Slot("ready","bool","val")),schema.fields());
        assertThrows(UnsupportedOperationException.class,()->schema.fields().clear());
        assertThrows(UnsupportedOperationException.class,()->audit.state().schemas().clear());
        assertEquals(audit.state(),stateAudit(new TreeMap<>(INLINE_STATE)).state());
        var error=assertThrows(IllegalArgumentException.class,()->dev.oreslang.compiler.OresCompiler.analyze(Parser.parse(INLINE_STATE.get("src/a.ores"))));
        assertTrue(error.getMessage().contains("ACTOR_SEALED_STATE_LOWERING_UNSUPPORTED"),error.getMessage());
    }
    @Test void inlineStatePinAndNominalCollisionFailClosed()throws Exception{
        var edited=new HashMap<>(INLINE_STATE);
        edited.put("src/a.ores",INLINE_STATE.get("src/a.ores").replace("counter = 0","counter = 1"));
        var stale=assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.auditInlineActorState(
                selector("billing"),consumer(INLINE_STATE),MANIFEST,edited));
        assertTrue(stale.getMessage().contains("source pin mismatch"));
        assertNotEquals(stateAudit(INLINE_STATE).snapshotIdentity(),stateAudit(edited).snapshotIdentity());
        edited.put("src/b.ores","namespace billing; define class Worker as end");
        var duplicate=assertThrows(IllegalArgumentException.class,()->stateAudit(edited));
        assertTrue(duplicate.getMessage().contains("duplicate actor/type identity"),duplicate.getMessage());
    }
    @Test void inlineStateRejectsExternalMethodNameCollision()throws Exception{
        var edited=new HashMap<>(INLINE_STATE);
        edited.put("src/b.ores","namespace billing; pub mtd (Worker self) counter(): int { return 1; }");
        var conflict=assertThrows(IllegalArgumentException.class,()->stateAudit(edited));
        assertTrue(conflict.getMessage().contains("invalid or conflicting schema"),conflict.getMessage());
    }

    private static final Map<String,String> ATTACHED_STATE=Map.of(
            "src/a.ores","namespace billing; declare pub actor Worker;",
            "src/b.ores","namespace billing; define state on actor Worker as { let int counter: 0; val bool ready: true; }",
            "src/c.ores","namespace other; pub fnc c(): int { return 3; }");
    private static PinnedNamespaceInventory.AttachedStateAudit attachedAudit(Map<String,String> sources)throws Exception{
        return PinnedNamespaceInventory.auditAttachedActorState(selector("billing"),consumer(sources),MANIFEST,sources);
    }
    @Test void attachedStateUsesExactCrossFileOriginsAndCannotLower()throws Exception{
        var result=attachedAudit(ATTACHED_STATE);
        var key=new dev.oreslang.types.ActorAttachedStateWitness.Key(result.snapshotIdentity(),"billing","Worker");
        var schema=result.state().schemas().get(key);
        assertEquals(1,result.state().schemas().size());
        assertEquals("src/a.ores",schema.actorUnit());
        assertEquals("src/b.ores",schema.stateUnit());
        assertEquals(List.of(new dev.oreslang.types.ActorAttachedStateWitness.Slot("counter","int","let"),
                new dev.oreslang.types.ActorAttachedStateWitness.Slot("ready","bool","val")),schema.fields());
        assertThrows(UnsupportedOperationException.class,()->schema.fields().clear());
        assertThrows(UnsupportedOperationException.class,()->result.state().schemas().clear());
        assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.admit(
                selector("billing"),consumer(ATTACHED_STATE),MANIFEST,ATTACHED_STATE));
        var ast=Parser.parseAttachedStateAudit(ATTACHED_STATE.get("src/b.ores"));
        var denied=assertThrows(IllegalArgumentException.class,()->dev.oreslang.types.TypeChecker.checkTypes(ast));
        assertTrue(denied.getMessage().contains("ATTACHED_STATE_LOWERING_UNSUPPORTED"),denied.getMessage());
    }
    @Test void attachedStateRejectsWrongNamespaceOrdinaryClassAndInlineActor()throws Exception{
        for(var replacement:List.of("namespace other; declare pub actor Worker;",
                "namespace billing; pub define class Worker as end","namespace billing; pub define actor Worker as end")){
            var edited=new HashMap<>(ATTACHED_STATE);
            edited.put("src/a.ores",replacement);
            var ex=assertThrows(IllegalArgumentException.class,()->attachedAudit(edited));
            assertTrue(ex.getMessage().contains("missing canonical local declare actor"),ex.getMessage());
        }
    }
    @Test void attachedStateRejectsDuplicateAndMethodCollision()throws Exception{
        var duplicate=new HashMap<>(ATTACHED_STATE);
        duplicate.put("src/c.ores",ATTACHED_STATE.get("src/b.ores"));
        assertTrue(assertThrows(IllegalArgumentException.class,()->attachedAudit(duplicate)).getMessage().contains("duplicate actor attachment"));
        var collision=new HashMap<>(ATTACHED_STATE);
        collision.put("src/c.ores","namespace billing; pub mtd (Worker self) counter(): int { return 1; }");
        assertTrue(assertThrows(IllegalArgumentException.class,()->attachedAudit(collision)).getMessage().contains("invalid or conflicting schema"));
    }
    @Test void attachedStateRejectsStalePinAndMalformedFields()throws Exception{
        var edited=new HashMap<>(ATTACHED_STATE);
        edited.put("src/b.ores",ATTACHED_STATE.get("src/b.ores").replace("counter: 0","counter: 1"));
        var ex=assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.auditAttachedActorState(
                selector("billing"),consumer(ATTACHED_STATE),MANIFEST,edited));
        assertTrue(ex.getMessage().contains("source pin mismatch"));
        assertNotEquals(attachedAudit(ATTACHED_STATE).snapshotIdentity(),attachedAudit(edited).snapshotIdentity());
        for(var fields:List.of("let int x: true;","let int x: call();","let int x: 0; let int x: 1;","pub let int x: 0;","")){
            edited.put("src/b.ores","namespace billing; define state on actor Worker as { "+fields+" }");
            assertThrows(IllegalArgumentException.class,()->attachedAudit(edited));
        }
    }

    private static final Map<String,String> FIELD_CONTRACT=Map.of(
            "src/a.ores","namespace billing; declare pub actor Worker implements WorkerApi;",
            "src/b.ores","namespace billing; define state on actor Worker as { let int counter: 0; val bool ready: true; } pub mtd (Worker self) ping(int y): int { return y; }",
            "src/c.ores","namespace billing; define pub contract WorkerApi for actor as let int counter; val bool ready; mtd ping(int x): int; end");
    private static PinnedNamespaceInventory.CombinedContractAudit fieldAudit(Map<String,String> sources)throws Exception{
        return PinnedNamespaceInventory.auditActorContractsWithAttachedState(selector("billing"),consumer(sources),MANIFEST,sources);
    }
    @Test void combinedContractDerivesAllFieldAndMethodOrigins()throws Exception{
        var receipt=fieldAudit(FIELD_CONTRACT);
        var key=receipt.contracts().fields().keySet().iterator().next();
        assertEquals(receipt.snapshotIdentity(),key.packageIdentity());
        var fields=receipt.contracts().fields().get(key);
        assertEquals(List.of("counter","ready"),fields.stream().map(dev.oreslang.types.ActorContractSignatureWitness.FieldProof::field).toList());
        for(var proof:fields){
            assertEquals("src/a.ores",proof.actorUnit());
            assertEquals("src/b.ores",proof.stateUnit());
            assertEquals("src/c.ores",proof.contractUnit());
        }
        assertEquals("ping",receipt.contracts().signatures().actors().get(key).getFirst().method());
        assertThrows(UnsupportedOperationException.class,()->fields.clear());
        assertThrows(UnsupportedOperationException.class,()->receipt.contracts().fields().clear());
        assertThrows(IllegalArgumentException.class,()->contractAudit(FIELD_CONTRACT));
        assertThrows(IllegalArgumentException.class,()->Parser.parse(FIELD_CONTRACT.get("src/c.ores")));
        var ast=Parser.parseAttachedStateAudit(FIELD_CONTRACT.get("src/c.ores"));
        assertThrows(IllegalArgumentException.class,()->dev.oreslang.types.TypeChecker.checkTypes(ast));
    }
    @Test void combinedContractRejectsMissingWrongTypeAndWrongBinding()throws Exception{
        for(String requirement:List.of("let int missing;","let bool counter;","val int counter;")){
            var edited=new HashMap<>(FIELD_CONTRACT);
            edited.put("src/c.ores",FIELD_CONTRACT.get("src/c.ores").replace("let int counter;",requirement));
            assertThrows(IllegalArgumentException.class,()->fieldAudit(edited));
        }
        var missing=new HashMap<>(FIELD_CONTRACT);
        missing.put("src/b.ores","namespace billing; pub mtd (Worker self) ping(int y): int { return y; }");
        assertThrows(IllegalArgumentException.class,()->fieldAudit(missing));
    }
    @Test void combinedContractRejectsCrossContractDuplicatesAndLateSignatureFailure()throws Exception{
        var edited=new HashMap<>(FIELD_CONTRACT);
        edited.put("src/a.ores",FIELD_CONTRACT.get("src/a.ores").replace("WorkerApi;","WorkerApi, OtherApi;"));
        edited.put("src/c.ores",FIELD_CONTRACT.get("src/c.ores")+" define pub contract OtherApi for actor as let int counter; end");
        final var duplicate=edited;
        assertThrows(IllegalArgumentException.class,()->fieldAudit(duplicate));
        edited=new HashMap<>(FIELD_CONTRACT);
        edited.put("src/c.ores",FIELD_CONTRACT.get("src/c.ores").replace("ping(int x)","ping(bool x)"));
        final var mismatch=edited;
        assertThrows(IllegalArgumentException.class,()->fieldAudit(mismatch));
    }
    @Test void combinedContractRejectsStalePinBeforeAnyFieldProof()throws Exception{
        var edited=new HashMap<>(FIELD_CONTRACT);
        edited.put("src/b.ores",FIELD_CONTRACT.get("src/b.ores").replace("counter: 0","counter: 1"));
        var error=assertThrows(IllegalArgumentException.class,()->PinnedNamespaceInventory.auditActorContractsWithAttachedState(
                selector("billing"),consumer(FIELD_CONTRACT),MANIFEST,edited));
        assertTrue(error.getMessage().contains("source pin mismatch"),error.getMessage());
        assertNotEquals(fieldAudit(FIELD_CONTRACT).snapshotIdentity(),fieldAudit(edited).snapshotIdentity());
    }
}
