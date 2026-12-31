package com.excent.audioenhancer.coordinator;

import com.excent.audioenhancer.Mode;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer.CapabilityPolicyFacts;
import com.excent.audioenhancer.coordinator.PluginPolicyReducer.TrackPolicyFacts;
import java.util.List;
import static com.excent.audioenhancer.coordinator.PluginPolicyReducer.*;

/** Only the last successfully published identities can be handed to a new session. */
public final class SpatialStartReducer {
    private SpatialStartReducer() {}
    public record Period(long queue, long window, String track) {
        private boolean valid() {
            return queue >= 0 && track != null && !track.isEmpty() && track.length() <= 90
                    && track.chars().allMatch(c -> c >= '0' && c <= '9');
        }
        String encode(long generation) {
            if (!valid() || generation <= 0) return "";
            String wire = generation + ":" + queue + ":" + (window < 0 ? generation : window) + ":" + track;
            return wire.length() <= 96 ? wire : "";
        }
    }

    public record Facts(Object player, long epoch, long session, Period current, Period next) {
        public static final Facts OFF = new Facts(null, 0, 0, null, null);
    }
    public record Plans(Facts facts, String commit, String prepare) {
        public static final Plans EMPTY = new Plans(Facts.OFF, "", "");
    }

    public static Facts eligible(Object owner, long epoch, long session, Period item, String policy,
                                 Period next, List<Mode> modes, CapabilityPolicyFacts cap) {
        if (item == null || !item.valid() || session <= 0) return Facts.OFF;
        boolean software = cap.softwareDolbySupported() && !cap.deferSpatialForUsb();
        boolean blocked = !software || POLICY_BYPASS.equals(policy) || POLICY_STEREO.equals(policy)
                || POLICY_SING.equals(policy);
        boolean commit = !blocked && (POLICY_PREFER.equals(policy) || POLICY_ATMOS.equals(policy));
        if (blocked || next == null || !POLICY_PREFER.equals(deriveSpatialPolicy(
                new TrackPolicyFacts(true, true, true, false, false, false, false, false, false,
                        null, modes, false), cap))) next = null;
        return new Facts(owner, epoch, session, commit ? item : null,
                next != null && next.queue != item.queue && !item.track.equals(next.track) ? next : null);
    }

    public static Plans plan(Plans last, Facts f, long generation) {
        if (f.player == null || f.session <= 0) return Plans.EMPTY;
        Facts prior = last.facts;
        boolean same = prior.player == f.player && prior.epoch == f.epoch;
        boolean playing = same && prior.session == f.session;
        Period current = f.current, next = f.next;
        String commit = "", prepare = "";
        if (current != null) {
            // The host can confirm a real window after a cold start. Keep the already
            // authorized synthetic id for this play only, never for a repeat or a new item.
            if (playing && prior.current != null && current.queue == prior.current.queue
                    && current.track.equals(prior.current.track)
                    && (current.window == prior.current.window || prior.current.window < 0)) commit = last.commit;
            else if (same && !playing && current.equals(prior.next)) commit = last.prepare;
            if (commit.isEmpty()) commit = current.encode(generation);
        }
        if (next != null && next.window >= 0 && next.valid() && (current == null ||
                current.queue != next.queue && !next.track.equals(current.track))) {
            prepare = playing && next.equals(prior.next) ? last.prepare : next.encode(generation);
        }
        return new Plans(f, commit, prepare);
    }
}
