package com.k1af.ft8af;

import static com.google.common.truth.Truth.assertThat;

import org.junit.Test;

/**
 * The slot-boundary PTT-off backstop must not cut a live carrier. Field log for
 * issue #982: with a 60 s tune running, "PTT: unkey still owed after link loss"
 * went out at the next 15 s boundary and dropped the rig to receive.
 */
public class MainViewModelSlotBoundaryUnkeyTest {

    @Test
    public void liveTune_isNotUnkeyed() {
        assertThat(MainViewModel.slotBoundaryMayUnkey(false, true)).isFalse();
    }

    @Test
    public void liveOver_isNotUnkeyed() {
        assertThat(MainViewModel.slotBoundaryMayUnkey(true, false)).isFalse();
    }

    @Test
    public void overStartingWhileATuneWindsDown_isNotUnkeyed() {
        assertThat(MainViewModel.slotBoundaryMayUnkey(true, true)).isFalse();
    }

    @Test
    public void nothingOnTheAir_settlesTheDebt() {
        // The backstop's job: a PTT-off lost to a dead link is re-sent.
        assertThat(MainViewModel.slotBoundaryMayUnkey(false, false)).isTrue();
    }
}
