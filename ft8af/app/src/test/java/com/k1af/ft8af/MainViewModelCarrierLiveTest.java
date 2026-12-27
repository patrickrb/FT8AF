package com.k1af.ft8af;

import static com.google.common.truth.Truth.assertThat;

import com.k1af.ft8af.rigs.CatLivenessTracker;

import org.junit.Test;

/**
 * The slot-boundary PTT-off backstop and the CAT watchdog must leave a live
 * carrier alone. Field log for issue #982: with a 60 s tune running, "PTT: unkey
 * still owed after link loss" went out at the next 15 s boundary and dropped the
 * rig to receive.
 */
public class MainViewModelCarrierLiveTest {

    @Test
    public void liveTune_counts() {
        assertThat(MainViewModel.carrierLive(false, true)).isTrue();
    }

    @Test
    public void liveOver_counts() {
        assertThat(MainViewModel.carrierLive(true, false)).isTrue();
    }

    @Test
    public void overStartingWhileATuneWindsDown_counts() {
        assertThat(MainViewModel.carrierLive(true, true)).isTrue();
    }

    @Test
    public void nothingOnTheAir_leavesTheBackstopFree() {
        // Also a tune past its deadline: its worker hung and won't unkey.
        assertThat(MainViewModel.carrierLive(false, false)).isFalse();
    }

    @Test
    public void longTuneOnARigSilentWhileKeyed_doesNotTripTheCatWatchdog() {
        CatLivenessTracker tracker = new CatLivenessTracker(8_000);
        tracker.start(0);
        tracker.onResponse(1_000);

        for (long now = 3_000; now <= 60_000; now += 3_000) {
            CatLivenessTracker.Tick tick =
                    tracker.tick(true, MainViewModel.carrierLive(false, true), now);
            assertThat(tick.probe).isFalse();
            assertThat(tick.event).isEqualTo(CatLivenessTracker.Event.NONE);
        }

        // Tune over: the quiet window restarts instead of tripping at once.
        assertThat(tracker.tick(true, MainViewModel.carrierLive(false, false), 63_000).event)
                .isEqualTo(CatLivenessTracker.Event.NONE);
    }
}
