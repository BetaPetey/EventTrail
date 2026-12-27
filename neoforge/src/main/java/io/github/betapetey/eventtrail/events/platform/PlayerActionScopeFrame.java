package io.github.betapetey.eventtrail.events.platform;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * GF-SCOPE: one open player-action scope on the server thread (plain state, no world access, so it can be tested).
 * It keeps the first unmasked preimage of every position changed while it is open, the positions the native place
 * paths own, the cells produce was dropped in and the masks; at close {@link #plan} says what each position writes.
 */
final class PlayerActionScopeFrame {
    /** Positions checked per scope; further first touches are counted, never silently dropped. */
    static final int MAX_TOUCHES = 4096;
    /** Item-entity cells kept per scope (the part-removal collector's bound). */
    static final int MAX_DROP_CELLS = 256;

    /** One position in one level ({@code level} is the level object itself, compared by identity). */
    record Key(Object level, BlockPos position) {
        Key {
            Objects.requireNonNull(level, "level");
            position = Objects.requireNonNull(position, "position").immutable();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && key.level == level && key.position.equals(position);
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(level) * 31 + position.hashCode();
        }
    }

    /**
     * The first unmasked touch of a position: its state before, and what the glue captured with it (the location
     * frame, the block-entity preimage and stored contents, the script detail). The glue's fields are opaque here.
     */
    static final class Touch {
        final Key key;
        final BlockState before;
        Object locationFrame;
        Object preimage;
        List<?> contents = List.of();
        String script;
        /**
         * Review-01 MAJOR-1: the state his own writes left when masked work (an explosion, a command, a suspended
         * neighbour callback or chunk task, bone meal, another player's nested action) first rewrote this position;
         * null while no masked write came. His row is planned from this state, never from the masked result.
         */
        BlockState partAfter;
        /** He wrote the position again after the masked write: his part cannot be told apart (no row, counted). */
        boolean mixed;
        /**
         * R2-3: the position was written while a real player's destroyBlock of that very position ran (the break
         * session's target, inside the BreakEvent a mod may cancel).
         */
        boolean destroyTarget;

        /**
         * G-BONEMEAL (the Owner, read 12:52 AM 12-05): this first touch was kept after bone meal in his own USE_ON
         * click (a block the growth put down or changed). It writes a row only for a place or a swap, and the bone
         * meal never taints it; every other mask does, as for any touch.
         */
        boolean growth;
        boolean quarkReset;
        BlockState quarkHarvestAfter;
        boolean quarkBreakWritten;
        boolean quarkPlaceWritten;
        /** A Digital Miner's side block: its break has no row of its own (the machine's main block has it). */
        boolean minerSide;

        Touch(Key key, BlockState before) {
            this.key = key;
            this.before = before;
        }

        boolean tainted() {
            return partAfter != null;
        }
    }

    /**
     * What one position writes at close. {@code partOnly}: {@code after} is his part before a masked write, not the
     * position's state at close (so no block entity is read for it from the level).
     */
    record Planned(Touch touch, PlayerActionScopeRules.Outcome outcome, BlockState after, boolean partOnly) {
        Planned(Touch touch, PlayerActionScopeRules.Outcome outcome, BlockState after) {
            this(touch, outcome, after, false);
        }
    }

    /**
     * The plan of one scope: rows in first-touch order, the right-click harvests refused by a guard, and the changed
     * positions refused because they cannot be proven his (a masked write mixed with his own, his part under a masked
     * write that needs a block entity, an unproven conversion). {@code liquidLevel} is the part of {@code unproven}
     * that is a liquid block's own level change (review-02 NIT 4: counted the same, logged at debug level).
     */
    record Plan(List<Planned> rows, int harvestRefused, int unproven, int liquidLevel) {
        /** GF-DIRECTSTORE (fix round 1, MINOR-3): whether a row is planned at {@code key} (null: none). */
        boolean rowAt(Key key) {
            if (key == null) return false;
            for (Planned planned : rows) if (planned.touch().key.equals(key)) return true;
            return false;
        }
    }

    final PlayerActionScopeRules.Kind kind;
    final Object clickedLevel;
    final BlockPos clicked;
    final Thread thread;
    /** D3: a fixed sequence's spots (a TICKET frame only), or null. */
    final Set<BlockPos> spots;
    /**
     * FC-2 (Owner (b)): a STEERED frame opened by {@code PlayerActionScopes#openPulled} for a cart pulled on foot. Only
     * such a frame takes the pulled-cart harvest branch of {@link #plan}; every other frame (an {@code openSteered}
     * frame included) is false and plans exactly as before.
     */
    final boolean pulled;
    private final Map<Key, Touch> touches = new LinkedHashMap<>();
    private final Set<Key> owned = new HashSet<>();
    private final Set<Key> newStateAllowed = new HashSet<>();
    private final Set<Key> dropCells = new HashSet<>();
    /** R2-3: the positions a real player's destroyBlock is breaking now, with their nesting depth. */
    private final Map<Key, Integer> destroying = new HashMap<>();
    private int suspended;
    private int foreign;
    private int foreignWrites;
    private boolean boneMeal;
    // A scope opened by the native payload boundary only observes its proven crop resets.
    boolean quarkHarvestOnly;
    private boolean breakSession;
    private int touchesNotChecked;
    /**
     * GF-DIRECTSTORE: first touches seen while a mask was on (read only by {@link #touchedOnlyAt}). G-BONEMEAL: a
     * growth touch kept after bone meal is counted too, so touchedOnlyAt answers exactly as before.
     */
    private int touchesMasked;
    private int dropCellsNotKept;
    private int outsideTicket;
    /** supplementaries#12: the top of the straight-down line an impact's own call is working along, or null. */
    private BlockPos lineTop;
    /** GF-SCOPE-TICKET: the positions counted in {@link #outsideTicket} (each once; bounded by MAX_TOUCHES). */
    private final Set<Key> outsideTicketSeen = new HashSet<>();
    /** GF-SCOPE-TICKET: a mod's later-tick ticket work running inside this scope, refused (never shares a scope). */
    private int ticketWork;
    private int ticketWorkWrites;
    /**
     * GF-SCOPE-TICKET (Advisor M1): sticky, set at the first {@link #ticketWorkBegin} and never cleared, so the
     * direct-store watch of this scope refuses even ticket work that wrote nothing.
     */
    private boolean ticketWorkSeen;

    PlayerActionScopeFrame(PlayerActionScopeRules.Kind kind, Object clickedLevel, BlockPos clicked, Thread thread) {
        this(kind, clickedLevel, clicked, thread, null, false);
    }

    /**
     * D3: a TICKET frame of a fixed sequence keeps first touches only at {@code spots}, the positions the player's
     * action fixed (immutable, the origin among them; see {@link SequenceTickets#spots}); null for every other frame.
     */
    PlayerActionScopeFrame(PlayerActionScopeRules.Kind kind, Object clickedLevel, BlockPos clicked, Thread thread,
                           Set<BlockPos> spots) {
        this(kind, clickedLevel, clicked, thread, spots, false);
    }

    /** {@code pulled} counts only for a STEERED frame (any other kind is never a pulled frame). */
    PlayerActionScopeFrame(PlayerActionScopeRules.Kind kind, Object clickedLevel, BlockPos clicked, Thread thread,
                           boolean pulled) {
        this(kind, clickedLevel, clicked, thread, null, pulled);
    }

    /** The one full constructor behind the D3 {@code spots} and the FC-2 {@code pulled} constructors. */
    private PlayerActionScopeFrame(PlayerActionScopeRules.Kind kind, Object clickedLevel, BlockPos clicked,
                                   Thread thread, Set<BlockPos> spots, boolean pulled) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.pulled = pulled && kind == PlayerActionScopeRules.Kind.STEERED;
        this.clickedLevel = clickedLevel;
        this.clicked = clicked == null ? null : clicked.immutable();
        this.thread = thread;
        if (spots != null && kind != PlayerActionScopeRules.Kind.TICKET) {
            throw new IllegalArgumentException("only a TICKET frame has sequence spots");
        }
        this.spots = spots == null ? null : Set.copyOf(spots);
        // A destroy scope is one destroyBlock call of its clicked position, open for the scope's whole life.
        if (kind == PlayerActionScopeRules.Kind.DESTROY && clickedLevel != null && this.clicked != null) {
            destroying.put(new Key(clickedLevel, this.clicked), 1);
        }
    }

    // ----- masks ----------------------------------------------------------------------------------------------------

    /**
     * A neighbour-changed callback of a block other than the clicked one, or a chunk task: no touch is kept. Shape
     * updates are never masked (a survival break removes a door's or bed's partner half through one).
     */
    void suspend() {
        suspended++;
    }

    void resume() {
        if (suspended > 0) suspended--;
    }

    boolean suspended() {
        return suspended > 0;
    }

    /** Whether a neighbour-changed callback at {@code position} must suspend the observer (not the clicked block). */
    boolean suspendsNeighbourUpdateAt(Object level, BlockPos position) {
        return clicked == null || level != clickedLevel || !clicked.equals(position);
    }

    /**
     * Review-01 MINOR-8: another real player's action runs nested inside this scope. It never joins: while it runs
     * no touch is kept, a position he already touched is tainted, and every block change it makes is counted.
     */
    void foreignBegin() {
        foreign++;
    }

    void foreignEnd() {
        if (foreign > 0) foreign--;
    }

    boolean foreign() {
        return foreign > 0;
    }

    int foreignDepth() {
        return foreign;
    }

    boolean unmaskedMekanismWrite(int foreignDepth) {
        return foreign == foreignDepth && suspended == 0 && !boneMeal;
    }

    /**
     * GF-SCOPE-TICKET (own check 1 MAJOR-2, NIT-2): a mod's later-tick ticket work runs inside this scope. A ticket never
     * shares a scope: it is masked as a nested other player's action is, and its block changes are counted apart.
     */
    void ticketWorkBegin() {
        foreign++;
        ticketWork++;
        ticketWorkSeen = true;
    }

    /** GF-SCOPE-TICKET (Advisor M1): ticket work ran inside this scope at any time while it was open (sticky). */
    boolean ticketWorkSeen() {
        return ticketWorkSeen;
    }

    void ticketWorkEnd() {
        if (ticketWork > 0) ticketWork--;
        if (foreign > 0) foreign--;
    }

    /** One block change made by a nested other player's action (or ticket work): refused, counted at close. */
    void foreignWrite() {
        if (ticketWork > 0) {
            ticketWorkWrites++;
        } else {
            foreignWrites++;
        }
    }

    int foreignWrites() {
        return foreignWrites;
    }

    /** GF-SCOPE-TICKET: block changes of ticket work refused inside this scope. */
    int ticketWorkWrites() {
        return ticketWorkWrites;
    }

    /**
     * Bone meal was used in this scope (Owner, R2-1). G-BONEMEAL (the Owner, read 12:52 AM 12-05): after it only his
     * own USE_ON click keeps a first touch, a growth touch that writes only a place or a swap row; every other frame
     * kind keeps none.
     */
    void boneMealUsed() {
        boneMeal = true;
    }

    boolean boneMealSeen() {
        return boneMeal;
    }

    /** A player break session (destroyBlock) ran inside this scope: its gains are GF-DROPPICK's, never withdrawals. */
    void breakSessionRan() {
        breakSession = true;
    }

    boolean hadBreakSession() {
        return breakSession;
    }

    /** R2-3: a real player's destroyBlock of {@code key} joined this scope; writes there are its target's. */
    void destroyBegin(Key key) {
        destroying.merge(key, 1, Integer::sum);
    }

    void destroyEnd(Key key) {
        destroying.computeIfPresent(key, (k, depth) -> depth > 1 ? depth - 1 : null);
    }

    boolean destroying(Key key) {
        return destroying.containsKey(key);
    }

    // ----- touches --------------------------------------------------------------------------------------------------

    /**
     * True when a first touch of this position may be kept now (not masked, not seen, room left; for a GRAVE_SNEAK
     * frame, only the grave's own level and position).
     */
    boolean wantsTouch(Key key) {
        // Graves design r6, 4.1 (CK MINOR-2): a sneak take's frame keeps a first touch only at its own grave.
        if (kind == PlayerActionScopeRules.Kind.GRAVE_SNEAK && !isClicked(key)) return false;
        if (suspended > 0 || foreign > 0 || boneMeal) {
            // GF-DIRECTSTORE (fix round 1, MINOR-2): a masked first touch is counted, read only by touchedOnlyAt.
            if (!touches.containsKey(key)) touchesMasked++;
            // G-BONEMEAL (the Owner, read 12:52 AM 12-05): after bone meal only his own USE_ON click, with no other
            // mask on, keeps a first touch (a growth touch), counted above all the same.
            if (suspended > 0 || foreign > 0 || kind != PlayerActionScopeRules.Kind.USE_ON) return false;
        }
        if (touches.containsKey(key)) return false;
        // GF-SCOPE-TICKET: a ticket's frame keeps a first touch only in its origin's level, near the origin; any other
        // unmasked change in its call is counted once per position (own check 1 NIT-1; past MAX_TOUCHES positions each
        // change is counted), never credited. G-SCOPE-IMPACT: a projectile impact's frame takes the same reach rule
        // around its hit block.
        if ((kind == PlayerActionScopeRules.Kind.TICKET || kind == PlayerActionScopeRules.Kind.IMPACT)
                && !nearTicketOrigin(key)) {
            if (outsideTicketSeen.size() >= MAX_TOUCHES || outsideTicketSeen.add(key)) outsideTicket++;
            return false;
        }
        if (touches.size() >= MAX_TOUCHES) {
            touchesNotChecked++;
            return false;
        }
        return true;
    }

    /**
     * supplementaries#12: from now on an IMPACT frame also keeps first touches straight below {@code top}, however far
     * down (null: no longer). Returns the line it replaces.
     */
    BlockPos lineDownFrom(BlockPos top) {
        BlockPos previous = lineTop;
        if (kind == PlayerActionScopeRules.Kind.IMPACT) lineTop = top == null ? null : top.immutable();
        return previous;
    }

    /**
     * GF-SCOPE-TICKET: the position is in the origin's own level (identity) and within the later-tick reach of the
     * origin on every axis ({@link LaterTickPlacements#MAX_REACH}); for a fixed sequence's frame (D3), it is one of
     * the sequence's spots (each within that reach). While an impact works along a line ({@link #lineDownFrom}), the
     * positions on it count too.
     */
    boolean nearTicketOrigin(Key key) {
        if (clicked == null || clickedLevel == null || key.level() != clickedLevel) return false;
        BlockPos position = key.position();
        if (lineTop != null && position.getX() == lineTop.getX() && position.getZ() == lineTop.getZ()
                && position.getY() <= lineTop.getY()) {
            return true;
        }
        if (spots != null) return position != null && spots.contains(position);
        int reach = LaterTickPlacements.MAX_REACH;
        return Math.abs(position.getX() - clicked.getX()) <= reach
                && Math.abs(position.getY() - clicked.getY()) <= reach
                && Math.abs(position.getZ() - clicked.getZ()) <= reach;
    }

    /** GF-SCOPE-TICKET: first touches a ticket's frame refused (another level, or out of reach). */
    int outsideTicket() {
        return outsideTicket;
    }

    /** Whether this position already has his first touch. */
    boolean touched(Key key) {
        return touches.containsKey(key);
    }

    /**
     * Review-01 MAJOR-1: a later write that changes a position he already touched ({@code current} is the state
     * just before it). A masked write ({@code externallyMasked}: a command or an explosion removing blocks in that
     * level; or this frame's own masks: suspended, another player's nested action, bone meal) taints the touch and
     * keeps the state his own writes left; a write of his after that mixes the two. G-BONEMEAL: bone meal never
     * taints a growth touch (one kept after it); every other mask does.
     */
    void rewrite(Key key, boolean externallyMasked, BlockState current) {
        Touch touch = touches.get(key);
        if (touch == null || current == null) return;
        if (destroying.containsKey(key)) touch.destroyTarget = true;
        boolean masked = externallyMasked || suspended > 0 || foreign > 0 || (boneMeal && !touch.growth);
        if (!touch.tainted()) {
            if (masked) touch.partAfter = current;
        } else if (!masked) {
            touch.mixed = true;
        }
    }

    Touch touch(Key key, BlockState before) {
        Touch touch = new Touch(key, before);
        touch.destroyTarget = destroying.containsKey(key);
        touch.growth = boneMeal;
        touches.put(key, touch);
        return touch;
    }

    /** The state a position had before its first kept change; null when no change was kept there. */
    BlockState firstState(Key key) {
        Touch touch = touches.get(key);
        return touch == null ? null : touch.before;
    }

    int touchesNotChecked() {
        return touchesNotChecked;
    }

    int touchCount() {
        return touches.size();
    }

    /** Every position with a kept first touch, in first-touch order, whoever writes its row. */
    Collection<Touch> touches() {
        return Collections.unmodifiableCollection(touches.values());
    }

    /** The placement boundary captured this position (a real player's place event inside the boundary). */
    void own(Key key) {
        owned.add(key);
    }

    /** The clicked position belongs to an exact bridge (the part-removal readers, p2gf-4 #7). */
    void ownClicked() {
        if (clicked != null && clickedLevel != null) owned.add(new Key(clickedLevel, clicked));
    }

    boolean owns(Key key) {
        return owned.contains(key);
    }

    /** An item entity joined the level in this cell while the scope was open. */
    void dropAt(Key cell) {
        if (dropCells.contains(cell)) return;
        if (dropCells.size() >= MAX_DROP_CELLS) {
            dropCellsNotKept++;
            return;
        }
        dropCells.add(cell);
    }

    boolean droppedAt(Key cell) {
        return dropCells.contains(cell);
    }

    int dropCellsNotKept() {
        return dropCellsNotKept;
    }

    /** GF-DIRECTSTORE: whether any item entity joined while the scope was open (kept or over the bound). */
    boolean anyDrop() {
        return !dropCells.isEmpty() || dropCellsNotKept > 0;
    }

    /**
     * GF-DIRECTSTORE: whether every kept block change is at {@code key}, none went unchecked (over the bound) and no
     * first touch was masked (suspended, another player's nested action, after bone meal), wherever it was. A change
     * {@link #allowNewState} let pass does not count.
     */
    boolean touchedOnlyAt(Key key) {
        if (touchesNotChecked > 0) return false;
        if (touchesMasked > 0) return false;
        for (Key touched : touches.keySet()) if (!touched.equals(key) && !newStateAllowed.contains(touched)) return false;
        return true;
    }

    /** Lets the player's own change at {@code key} pass when {@code now}, the block there, is the block it was. */
    void allowNewState(Key key, Block now) {
        Touch touch = touches.get(key);
        if (touch != null && !touch.tainted() && touch.before.getBlock() == now) newStateAllowed.add(key);
    }

    boolean isClicked(Key key) {
        return clicked != null && key.level() == clickedLevel && clicked.equals(key.position());
    }

    // ----- close ----------------------------------------------------------------------------------------------------

    /**
     * What every touched position writes, in first-touch order. Positions the placement boundary captured are skipped
     * (they are the boundary's, whatever the multi-place setting). A position {@code alreadyWritten} (another
     * EventTrail writer wrote a block row there while the scope was open) is skipped, except that a harvest there
     * still writes the reset crop's place row. Refused harvests are counted, never written.
     *
     * <p>Review-01 MAJOR-1: a tainted position (masked work rewrote it after his touch) is planned from the state his
     * own writes left, so the masked result (an explosion's fire on a bed's cell) is never his. When his part cannot
     * be told apart (he wrote again after the masked write) or would need a block entity the level no longer holds,
     * the position writes no row and is counted in {@link Plan#unproven}; so is an unproven conversion.</p>
     *
     * @param finalState the state of a position at close
     * @param handedOver whether the player's inventory gained items during the call (produce handed over; it
     *                   counts only for the clicked position)
     */
    Plan plan(Function<Key, BlockState> finalState, Predicate<Touch> alreadyWritten, boolean handedOver) {
        List<Planned> rows = new ArrayList<>();
        int refused = 0;
        int unproven = 0;
        int liquidLevel = 0;
        for (Touch touch : touches.values()) {
            if (owned.contains(touch.key)) continue;
            if (touch.mixed) {
                unproven++;
                continue;
            }
            boolean partOnly = touch.tainted();
            BlockState after = partOnly ? touch.partAfter : finalState.apply(touch.key);
            if (touch.quarkReset) {
                if (touch.quarkHarvestAfter != null && after == touch.quarkHarvestAfter
                        && !(touch.quarkBreakWritten && touch.quarkPlaceWritten)) {
                    rows.add(new Planned(touch, PlayerActionScopeRules.Outcome.HARVEST, after, partOnly));
                }
                continue;
            }
            boolean produce = droppedAt(touch.key) || (handedOver && isClicked(touch.key));
            PlayerActionScopeRules.Outcome outcome =
                    PlayerActionScopeRules.classify(touch.before, after, kind, produce, touch.destroyTarget);
            // FC-2 (Owner (b)): only a pulled frame may turn its refused crop reset into a harvest, when the produce
            // was dropped in the cell directly above; every other frame never reaches this test.
            if (pulled && outcome == PlayerActionScopeRules.Outcome.HARVEST_REFUSED
                    && PlayerActionScopeRules.pulledHarvest(touch.before, after,
                    droppedAt(new Key(touch.key.level(), touch.key.position().above())))) {
                outcome = PlayerActionScopeRules.Outcome.HARVEST;
            }
            // G-BONEMEAL (the Owner, read 12:52 AM 12-05): a growth touch writes only a place or a swap row; any other
            // outcome (a break, a same-Block age-up, a harvest, a fluid change, an unproven change) writes nothing and
            // is counted nowhere.
            if (touch.growth && outcome != PlayerActionScopeRules.Outcome.PLACE
                    && outcome != PlayerActionScopeRules.Outcome.SWAP) continue;
            if (outcome == PlayerActionScopeRules.Outcome.NONE) continue;
            if (outcome == PlayerActionScopeRules.Outcome.HARVEST_REFUSED) {
                refused++;
                continue;
            }
            if (outcome == PlayerActionScopeRules.Outcome.UNPROVEN
                    || (partOnly && after.hasBlockEntity() && writesAfterState(outcome))) {
                unproven++;
                if (outcome == PlayerActionScopeRules.Outcome.UNPROVEN
                        && PlayerActionScopeRules.liquidLevelChange(touch.before, after)) liquidLevel++;
                continue;
            }
            if (alreadyWritten.test(touch)) {
                // A harvest whose ripe crop another writer broke (a mod's destroyBlock): only the reset crop is ours.
                if (outcome == PlayerActionScopeRules.Outcome.HARVEST) {
                    rows.add(new Planned(touch, PlayerActionScopeRules.Outcome.PLACE, after, partOnly));
                }
                continue;
            }
            rows.add(new Planned(touch, outcome, after, partOnly));
        }
        return new Plan(List.copyOf(rows), refused, unproven, liquidLevel);
    }

    /** Outcomes whose rows carry the state after (and its block entity): place, swap and the harvest's place. */
    private static boolean writesAfterState(PlayerActionScopeRules.Outcome outcome) {
        return outcome == PlayerActionScopeRules.Outcome.PLACE || outcome == PlayerActionScopeRules.Outcome.SWAP
                || outcome == PlayerActionScopeRules.Outcome.HARVEST;
    }
}
