package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.events.evidence.ActorProvenance;
import io.github.betapetey.eventtrail.events.evidence.ExplosionActorProvenance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;

import java.util.Objects;
import java.util.Optional;

/** NeoForge live-object boundary for exact human explosion attribution. */
public final class NeoForgeExplosionActorProvenance {
    private NeoForgeExplosionActorProvenance() {
    }

    public static Optional<ActorProvenance> resolve(Explosion explosion) {
        return resolve(null, explosion);
    }

    /**
     * As {@link #resolve(Explosion)}, with the explosion's own level (an Explosion has no public level getter). Only the
     * attack-removal rule reads the level; a null level never proves it.
     */
    public static Optional<ActorProvenance> resolve(Level level, Explosion explosion) {
        Objects.requireNonNull(explosion, "explosion");
        Entity direct = explosion.getDirectSourceEntity();
        LivingEntity indirect = explosion.getIndirectSourceEntity();
        // Exclusion precedes exact-action attribution and environment fallback.
        // A recognized synthetic source must never become a neutral explosion.
        if (excludedPlayerSources(direct, indirect)) return Optional.empty();
        // FU-415 (Owner 12:12 AM 12-06): an explosion set off while a command runs names no player, even when the
        // command set it off "as" a player or with a player as its source; it gets the same neutral row as an
        // explosion no player caused. A failure to read the command state answers "in a command" (credit no one).
        if (CommandPresence.inCommand()) return Optional.of(neutralSource(direct));
        if (io.github.betapetey.eventtrail.events.spells.IronsSpellAuditRuntime.denyExplosion(explosion)) {
            return Optional.of(neutralSource(direct));
        }
        if (io.github.betapetey.eventtrail.events.spells.ArsSpellAuditRuntime.denyExplosion(explosion)) {
            return Optional.of(neutralSource(direct));
        }
        if (direct instanceof Player player) {
            // FU-288, kill credit B: a player as the explosion's own source is theirs only inside their own click, key
            // press, attack, action scope or marked ability hit; otherwise a neutral row. A command never reaches here
            // (FU-415 above).
            if (!ActedProof.provesExplosion(player)) {
                return Optional.of(neutralSource(direct));
            }
            return playerActor(
                    player,
                    ActorProvenance.Causality.DIRECT,
                    "Player explosion");
        }

        if (indirect instanceof Player player
                && exactPlayerAction(direct, player)) {
            return playerActor(
                    player,
                    ActorProvenance.Causality.IMMEDIATE_SECONDARY,
                    sourceName(direct) + " caused by player");
        }

        // GF-LAUNCH E4 and E5: no indirect source (an ownerless mod TNT, a TraceableEntity explosive that is no
        // PrimedTnt, an ownerless projectile), but the direct entity carries a launch mark of an online real player.
        if (indirect == null && direct != null) {
            Player launcher = NeoForgeLaunchEvidence.markedLauncher(direct);
            if (launcher != null) {
                return playerActor(
                        launcher,
                        ActorProvenance.Causality.IMMEDIATE_SECONDARY,
                        sourceName(direct) + " caused by player");
            }
            // The Owner's ghast rule: exact proof names the player who set off the crystal or cart.
            Player contact = NeoForgeLaunchEvidence.contactExplosionActor(direct);
            if (contact != null) {
                return playerActor(contact, ActorProvenance.Causality.IMMEDIATE_SECONDARY, sourceName(direct) + " caused by player");
            }
        }

        // GF-LAUNCH rule 4 and E8: a null-source explosion set off inside a player's own action scope or his proven
        // projectile's tick names him.
        if (indirect == null && direct == null) {
            Player actor = NeoForgeLaunchEvidence.nullSourceExplosionActor();
            if (actor != null) {
                return playerActor(
                        actor,
                        ActorProvenance.Causality.IMMEDIATE_SECONDARY,
                        "explosion caused by player");
            }
            // Draconic #11 G: a null-source blast the player's own melee hit set off by removing its target, centred
            // exactly on that removed target (a Guardian Crystal broken by his attack).
            Player attacker = NeoForgeLaunchEvidence.attackRemovalExplosionActor(level, explosion);
            if (attacker != null) {
                return playerActor(
                        attacker,
                        ActorProvenance.Causality.IMMEDIATE_SECONDARY,
                        "explosion caused by player");
            }
        }

        return Optional.of(neutralSource(direct));
    }

    private static String sourceName(Entity direct) {
        return direct instanceof PrimedTnt
                ? "TNT"
                : direct instanceof Projectile
                ? "projectile"
                : "explosion";
    }

    /**
     * GF-FAKEPLAYER-ID (B51): a direct player source is the acting player, so it must also be the PlayerList's own
     * object for its UUID. The indirect source is a stored owner (a TNT's igniter, a projectile's shooter) that is
     * credited only with packet-scoped proof of its own action, and may have left the list since; it stays type-only.
     */
    static boolean excludedPlayerSources(Entity direct, LivingEntity indirect) {
        return (direct instanceof Player directPlayer
                && !NeoForgePlayerProvenance.isAdmittedPlayer(directPlayer))
                || (indirect instanceof Player indirectPlayer
                && NeoForgePlayerProvenance.isSynthetic(indirectPlayer));
    }

    private static boolean exactPlayerAction(Entity direct, Player player) {
        if (direct instanceof PrimedTnt tnt) {
            // GF-LAUNCH rule 3: a PrimedTnt of a mod's type counts like vanilla TNT once GF-LAUNCH marked it.
            return (tnt.getType() == EntityType.TNT || NeoForgeLaunchEvidence.countsLikeVanillaTnt(tnt))
                    && NeoForgeTntActionAuditBridge.wasIgnitedByPlayerAction(
                            tnt, player.getUUID());
        }
        if (direct instanceof Projectile projectile) {
            return NeoForgeProjectileActionAuditBridge.wasLaunchedByPlayerAction(
                    projectile, player.getUUID());
        }
        // GF-LAUNCH rule 1: an owned effect entity (EvokerFangs, a TraceableEntity explosive) marked by him.
        return NeoForgeLaunchEvidence.provesEffect(direct, player.getUUID());
    }

    private static Optional<ActorProvenance> playerActor(
            Player player,
            ActorProvenance.Causality causality,
            String trackedDetail) {
        return ExplosionActorProvenance.playerIdentity(
                player.getUUID(),
                player.getName().getString(),
                NeoForgePlayerProvenance.isSynthetic(player),
                causality,
                trackedDetail);
    }

    private static ActorProvenance neutralSource(Entity direct) {
        if (direct == null) {
            return ActorProvenance.environment("Environment", "Explosion");
        }
        try {
            String sourceName = direct.getType().getDescription().getString();
            return ActorProvenance.environment(sourceName, "Caused by: " + sourceName);
        } catch (RuntimeException | LinkageError | StackOverflowError failure) {
            return ActorProvenance.environment(
                    "Explosion source", "Caused by an unidentified explosion source");
        }
    }
}
