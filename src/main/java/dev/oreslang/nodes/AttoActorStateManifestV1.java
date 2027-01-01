package dev.oreslang.nodes;

import dev.oreslang.ast.ActorMigration;
import dev.oreslang.runtime.SourceActorCheckpointCodecV1;
import dev.oreslang.runtime.ActorRuntime;
import dev.oreslang.runtime.AttoActorStateMigratorV1;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Compile-time admission of an actor hot upgrade (atto-cbc21 HU02, HU03).
 *
 * <p>{@code --check --actor-state-manifest=PATH} records the upgrade identity
 * of every actor in a unit. Checking the next version with
 * {@code --upgrade-from=PATH} reports the refusals that
 * {@code ActorRef.upgrade} would otherwise raise at run time. LLVM has the
 * same options (AttoActorStateManifestV1.hpp), but its manifest is a separate
 * format, because an in-place upgrade never crosses backends.</p>
 *
 * <p>The manifest is a compatibility record, not authority: nothing proves that
 * it describes the code that is running, so the runtime keeps its own check.</p>
 */
public final class AttoActorStateManifestV1 {
    private static final String HEADER = "atto.actor.state-manifest.java.v2";
    /** Without the message types, so any change of them is refused. */
    private static final String OLD_HEADER = "atto.actor.state-manifest.java.v1";
    private static final String DIGEST = "[0-9a-f]{64}";

    /**
     * What an upgrade compares, minus the code digest, which may differ.
     *
     * @param messageAbi the text behind its digest, or null if the manifest has none
     */
    public record Actor(String stateDescriptor, String messageAbiSha256, String controlContractSha256, String messageAbi) { }

    private AttoActorStateManifestV1() { }

    /**
     * One record per actor, sorted by name, LF endings, {@code end} last:
     * {@code actor <Name> <message ABI> <control contract> <SHA-256 of the state line>}
     * then {@code state <canonical descriptor>} and {@code messages <message ABI>}.
     */
    public static String render(Map<String, ActorRuntime.SourceUpgradeIdentity> actors) {
        StringBuilder out = new StringBuilder(HEADER).append('\n');
        new TreeMap<>(actors).forEach((name, id) -> out.append("actor ").append(name)
                .append(' ').append(id.messageAbiSha256())
                .append(' ').append(id.controlContractSha256())
                .append(' ').append(id.stateSchemaSha256())
                .append("\nstate ").append(id.stateDescriptor())
                .append("\nmessages ").append(id.messageAbi()).append('\n'));
        return out.append("end\n").toString();
    }

    public static Map<String, Actor> parse(String text) {
        String[] lines = text.split("\n", -1);
        int last = lines.length - 1;
        boolean old = lines[0].equals(OLD_HEADER);
        if (last < 1 || !old && !lines[0].equals(HEADER) || !lines[last].isEmpty() || !lines[last - 1].equals("end")) {
            throw invalid("unknown format or truncated");
        }
        Map<String, Actor> actors = new TreeMap<>();
        int size = old ? 2 : 3;
        if ((last - 2) % size != 0) throw invalid("truncated");
        for (int i = 1; i < last - 1; i += size) {
            String[] head = lines[i].split(" ", -1);
            if (head.length != 5 || !head[0].equals("actor") || !head[2].matches(DIGEST)
                    || !head[3].matches(DIGEST) || !lines[i + 1].startsWith("state ")) {
                throw invalid("bad record at line " + (i + 1));
            }
            String descriptor = lines[i + 1].substring("state ".length());
            if (!SourceActorCheckpointCodecV1.digest(descriptor).equals(head[4])) {
                throw invalid("state does not match its digest at line " + (i + 2));
            }
            try {
                if (!AttoActorStateMigratorV1.Descriptor.parse(descriptor).actorType().equals(head[1])) {
                    throw invalid("state of another actor at line " + (i + 2));
                }
            } catch (IllegalArgumentException malformed) {
                throw invalid(malformed.getMessage());
            }
            String messages = null;
            if (!old) {
                messages = lines[i + 2].startsWith("messages ") ? lines[i + 2].substring("messages ".length()) : "";
                if (!SourceActorCheckpointCodecV1.digest(messages).equals(head[2]))
                    throw invalid("messages do not match their digest at line " + (i + 3));
            }
            if (actors.put(head[1], new Actor(descriptor, head[2], head[3], messages)) != null) {
                throw invalid("duplicate actor at line " + (i + 1));
            }
        }
        return actors;
    }

    /** Every reason why an actor of {@code from} cannot be upgraded in place; empty means admitted. */
    public static List<String> refusals(Map<String, Actor> from,
                                        Map<String, ActorRuntime.SourceUpgradeIdentity> to) {
        List<String> out = new ArrayList<>();
        from.forEach((name, old) -> {
            ActorRuntime.SourceUpgradeIdentity now = to.get(name);
            String actor = ": actor " + name + ": ";
            if (now == null) {
                out.add("E_UPGRADE_ACTOR_REMOVED" + actor + "not defined by this version");
                return;
            }
            if (!old.messageAbiSha256().equals(now.messageAbiSha256())
                    && !now.comparesMessagesWith(old.messageAbi())) {
                out.add("E_UPGRADE_SEAM_INCOMPATIBLE" + actor + "message protocol changed, and cannot be compared");
            }
            if (!old.controlContractSha256().equals(now.controlContractSha256())) {
                out.add("E_UPGRADE_SEAM_INCOMPATIBLE" + actor + "supervisor contract changed");
            }
            var plan = AttoActorStateMigratorV1.plan(
                    AttoActorStateMigratorV1.Descriptor.parse(old.stateDescriptor()),
                    AttoActorStateMigratorV1.Descriptor.parse(now.stateDescriptor()));
            // A block that names exactly the previous fields answers for all of them.
            if (now.upgradesFrom().contains(ActorMigration.schema(AttoActorStateMigratorV1.Descriptor
                    .parse(old.stateDescriptor()).fields().stream()
                    .map(field -> new ActorMigration.Field(field.name(), field.type())).toList()))) return;
            String migrator = now.upgradesFrom().isEmpty() ? ", which needs an explicit migrator"
                    : ", and no 'upgrade from' block names exactly the previous fields";
            for (AttoActorStateMigratorV1.Step step : plan.steps()) {
                switch (step) {
                    case AttoActorStateMigratorV1.Drop drop -> out.add("E_UPGRADE_MIGRATE_MISSING" + actor
                            + "field '" + drop.name() + "' was removed or renamed" + migrator);
                    case AttoActorStateMigratorV1.NeedsHandler retype -> out.add("E_UPGRADE_MIGRATE_MISSING" + actor
                            + "field '" + retype.name() + "' changed type from " + retype.oldType() + " to "
                            + retype.newType() + migrator);
                    case AttoActorStateMigratorV1.Initialize init -> {
                        if (!now.constantInitializedFields().contains(init.name())) {
                            out.add("E_UPGRADE_FIELD_UNSOURCED" + actor + "new field '" + init.name()
                                    + "' has no literal initializer to start from");
                        }
                    }
                    case AttoActorStateMigratorV1.Carry carried -> { }
                }
            }
        });
        return out;
    }

    private static IllegalArgumentException invalid(String why) {
        return new IllegalArgumentException("E_UPGRADE_MANIFEST_INVALID: " + why);
    }
}
