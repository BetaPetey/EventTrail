package io.github.betapetey.eventtrail.events.platform;

import io.github.betapetey.eventtrail.events.spells.ArsSpellAuditRuntime;
import io.github.betapetey.eventtrail.events.spells.IronsSpellAuditRuntime;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;

/**
 * Everything {@link ExplosionCause} may ask before it names a player. An interface of its own so that the rules can be
 * tested without a running server.
 */
interface ExplosionProofs {
    ExplosionProofs LIVE = new Live();

    /** A machine's player and no person. */
    boolean isMadeUp(Player player);

    /** The very object the server keeps for a person who is online. */
    boolean isServersOwn(Player player);

    boolean commandRuns();

    /** Iron's Spells' own rule says that nobody may be named for this explosion. */
    boolean ironsSpellNamesNobody(Explosion explosion);

    /** The same for Ars Nouveau. */
    boolean arsSpellNamesNobody(Explosion explosion);

    /** This player is clicking, attacking or pressing something right now. */
    boolean isActing(Player player);

    boolean litBy(PrimedTnt tnt, Player player);

    /** A mod's TNT whose lighting was seen, so that it counts like Minecraft's own. */
    boolean lightingWasSeen(PrimedTnt tnt);

    boolean shotBy(Projectile shot, Player player);

    boolean setOffBy(Entity thing, Player player);

    /** Who launched a thing that has no owner; null when nobody is proven. */
    Player launcherOf(Entity thing);

    /** Who has just hit an end crystal or a TNT minecart; null when nobody is proven. */
    Player hitterOf(Entity thing);

    /** In whose action or whose shot's flight the server is right now; null when nobody is proven. */
    Player doerRightNow();

    /** Whose blow has just removed what stood exactly at the centre; null when nobody is proven. */
    Player removerAtCentre(Level level, Explosion explosion);

    /** The proofs of the running server. */
    final class Live implements ExplosionProofs {
        private Live() {
        }

        @Override
        public boolean isMadeUp(Player player) {
            return NeoForgePlayerProvenance.isSynthetic(player);
        }

        @Override
        public boolean isServersOwn(Player player) {
            return NeoForgePlayerProvenance.isAdmittedPlayer(player);
        }

        @Override
        public boolean commandRuns() {
            return CommandPresence.inCommand();
        }

        @Override
        public boolean ironsSpellNamesNobody(Explosion explosion) {
            return IronsSpellAuditRuntime.denyExplosion(explosion);
        }

        @Override
        public boolean arsSpellNamesNobody(Explosion explosion) {
            return ArsSpellAuditRuntime.denyExplosion(explosion);
        }

        @Override
        public boolean isActing(Player player) {
            return ActedProof.provesExplosion(player);
        }

        @Override
        public boolean litBy(PrimedTnt tnt, Player player) {
            return NeoForgeTntActionAuditBridge.wasIgnitedByPlayerAction(tnt, player.getUUID());
        }

        @Override
        public boolean lightingWasSeen(PrimedTnt tnt) {
            return NeoForgeLaunchEvidence.countsLikeVanillaTnt(tnt);
        }

        @Override
        public boolean shotBy(Projectile shot, Player player) {
            return NeoForgeProjectileActionAuditBridge.wasLaunchedByPlayerAction(shot, player.getUUID());
        }

        @Override
        public boolean setOffBy(Entity thing, Player player) {
            return NeoForgeLaunchEvidence.provesEffect(thing, player.getUUID());
        }

        @Override
        public Player launcherOf(Entity thing) {
            return NeoForgeLaunchEvidence.markedLauncher(thing);
        }

        @Override
        public Player hitterOf(Entity thing) {
            return NeoForgeLaunchEvidence.contactExplosionActor(thing);
        }

        @Override
        public Player doerRightNow() {
            return NeoForgeLaunchEvidence.nullSourceExplosionActor();
        }

        @Override
        public Player removerAtCentre(Level level, Explosion explosion) {
            return NeoForgeLaunchEvidence.attackRemovalExplosionActor(level, explosion);
        }
    }
}
