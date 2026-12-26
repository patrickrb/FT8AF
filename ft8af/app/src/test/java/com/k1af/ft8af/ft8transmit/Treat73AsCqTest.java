package com.k1af.ft8af.ft8transmit;

import static com.google.common.truth.Truth.assertThat;

import com.k1af.ft8af.Ft8Message;
import com.k1af.ft8af.GeneralVariables;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * "Treat 73 and RR73 as CQ" setting: auto-call (Hunt / followed stations) may also
 * pick a station that is signing off with someone else, not just one calling CQ.
 */
@RunWith(RobolectricTestRunner.class)
public class Treat73AsCqTest {

    private static final int RX_SLOT_MS = 15_000; // an odd slot; we transmit in the even one

    private FT8TransmitSignal signal;

    @Before
    public void setUp() {
        resetGlobals();
        GeneralVariables.myCallsign = "K1AF";
        GeneralVariables.noReplyLimit = 3;
        GeneralVariables.autoFollowCQ = true;
        GeneralVariables.treat73AsCQ = true;
        signal = new FT8TransmitSignal(null, null, null);
        signal.setTransmit(new TransmitCallsign(1, 0, "CQ", 1500f, 1, 0), 6, "");
    }

    @After
    public void tearDown() {
        resetGlobals();
    }

    private static void resetGlobals() {
        GeneralVariables.myCallsign = "";
        GeneralVariables.noReplyCount = 0;
        GeneralVariables.noReplyLimit = 0;
        GeneralVariables.houndMode = false;
        GeneralVariables.autoFollowCQ = false;
        GeneralVariables.autoCallFollow = false;
        GeneralVariables.autoCQAfterQSO = false;
        GeneralVariables.huntPotaOnly = false;
        GeneralVariables.synFrequency = false;
        GeneralVariables.treat73AsCQ = false;
        GeneralVariables.respectDirectionalCQ = false;
        GeneralVariables.myContinent = null;
        GeneralVariables.followCallsign.clear();
        GeneralVariables.QSL_Callsign_list.clear();
        GeneralVariables.qslRecordList.clear();
        GeneralVariables.transmitMessages.clear();
    }

    private static Ft8Message msg(int i3, String to, String from, String extra) {
        Ft8Message msg = new Ft8Message(i3, 0, to, from, extra);
        msg.utcTime = RX_SLOT_MS;
        msg.band = GeneralVariables.band;
        msg.snr = -10;
        return msg;
    }

    private static Ft8Message msg(String to, String from, String extra) {
        return msg(1, to, from, extra);
    }

    private void decode(Ft8Message... msgs) {
        signal.parseMessageToFunction(new ArrayList<>(Arrays.asList(msgs)));
    }

    private void assertCalling(String callsign) {
        assertThat(signal.getToCallsignString()).isEqualTo(callsign);
        assertThat(signal.getFunctionOrder()).isEqualTo(1);
    }

    private void assertIdle() {
        assertThat(signal.getToCallsignString()).isEqualTo("CQ");
        assertThat(signal.getFunctionOrder()).isEqualTo(6);
    }

    // ---- which messages invite a call ----

    @Test
    public void cq_alwaysInvites() {
        assertThat(FT8TransmitSignal.invitesAutoCall(msg("CQ", "W9XYZ", "EN37"), false)).isTrue();
        assertThat(FT8TransmitSignal.invitesAutoCall(msg("CQ", "W9XYZ", "EN37"), true)).isTrue();
    }

    @Test
    public void signOff_invitesOnlyWhenEnabled() {
        for (String extra : new String[]{"73", "RR73"}) {
            Ft8Message m = msg("N2JFD", "W9XYZ", extra);
            assertThat(FT8TransmitSignal.invitesAutoCall(m, true)).isTrue();
            assertThat(FT8TransmitSignal.invitesAutoCall(m, false)).isFalse();
        }
    }

    @Test
    public void midQsoMessages_neverInvite() {
        for (String extra : new String[]{"EN37", "-10", "R-10", "RRR", "", null}) {
            assertThat(FT8TransmitSignal.invitesAutoCall(
                    msg("N2JFD", "W9XYZ", extra), true)).isFalse();
        }
    }

    @Test
    public void ourOwnSignOffs_neverInvite() {
        assertThat(FT8TransmitSignal.invitesAutoCall(msg("K1AF", "W9XYZ", "73"), true)).isFalse();
        assertThat(FT8TransmitSignal.invitesAutoCall(msg("W9XYZ", "K1AF", "73"), true)).isFalse();
    }

    @Test
    public void onlyFramesWithARealSender_invite() {
        assertThat(FT8TransmitSignal.invitesAutoCall(
                msg(4, "<N2JFD>", "PJ4/W9XYZ", "RR73"), true)).isTrue();
        // i3=0: free text, or a DXpedition combo
        assertThat(FT8TransmitSignal.invitesAutoCall(
                msg(0, "N2JFD", "W9XYZ", "73"), true)).isFalse();
        // unresolved hash / no sender
        assertThat(FT8TransmitSignal.invitesAutoCall(
                msg(4, "N2JFD", "<...>", "73"), true)).isFalse();
        assertThat(FT8TransmitSignal.invitesAutoCall(
                msg("N2JFD", null, "73"), true)).isFalse();
    }

    // ---- the sequencer acts on it ----

    @Test
    public void hunt_callsStationSendingRr73() {
        decode(msg("N2JFD", "W9XYZ", "RR73"));
        assertCalling("W9XYZ");
    }

    @Test
    public void hunt_callsStationSending73() {
        decode(msg("N2JFD", "W9XYZ", "73"));
        assertCalling("W9XYZ");
    }

    @Test
    public void settingOff_huntIgnoresSignOff() {
        GeneralVariables.treat73AsCQ = false;
        decode(msg("N2JFD", "W9XYZ", "RR73"));
        assertIdle();
    }

    @Test
    public void autoCallOff_signOffIsIgnored() {
        GeneralVariables.autoFollowCQ = false;
        decode(msg("N2JFD", "W9XYZ", "RR73"));
        assertIdle();
    }

    @Test
    public void huntOff_onlyFollowedStationIsCalled() {
        GeneralVariables.autoFollowCQ = false;
        GeneralVariables.autoCallFollow = true;
        GeneralVariables.followCallsign.add("W9XYZ");
        decode(msg("N2JFD", "KN6KI", "73"));
        assertIdle();
        decode(msg("N2JFD", "W9XYZ", "73"));
        assertCalling("W9XYZ");
    }

    @Test
    public void alreadyWorkedStation_isNotCalled() {
        GeneralVariables.QSL_Callsign_list.add("W9XYZ");
        decode(msg("N2JFD", "W9XYZ", "RR73"));
        assertIdle();
    }

    @Test
    public void stationCallingUs_stillWinsOverSignOff() {
        decode(msg("K1AF", "KN6KI", "CM87"), msg("N2JFD", "W9XYZ", "RR73"));
        assertThat(signal.getToCallsignString()).isEqualTo("KN6KI");
    }

    @Test
    public void potaOnlyHunt_skipsUnspottedSignOff() {
        GeneralVariables.huntPotaOnly = true;
        decode(msg("N2JFD", "W9XYZ", "RR73"));
        assertIdle();
    }

    /** W9XYZ is heard sending {@code cq}, then RR73 to someone else. */
    private void hearCqThenSignOff(String cq) {
        GeneralVariables.respectDirectionalCQ = true;
        GeneralVariables.myContinent = "NA";
        signal.recordBandActivity(new ArrayList<>(Arrays.asList(msg(cq, "W9XYZ", "EN37"))));
        decode(msg("DL1ABC", "W9XYZ", "RR73"));
    }

    @Test
    public void signOffAfterCqForAnotherContinent_isNotCalled() {
        hearCqThenSignOff("CQ EU");
        assertIdle();
    }

    @Test
    public void signOffAfterLaterPlainCq_isCalled() {
        hearCqThenSignOff("CQ EU");
        hearCqThenSignOff("CQ");// the latest CQ wins
        assertCalling("W9XYZ");
    }

    @Test
    public void bandChange_forgetsDirectionalCq() {
        hearCqThenSignOff("CQ EU");
        signal.clearBandActivity();
        decode(msg("DL1ABC", "W9XYZ", "RR73"));
        assertCalling("W9XYZ");
    }

    @Test
    public void giveUpFallback_followsTheSetting() {
        signal.setTransmit(new TransmitCallsign(1, 0, "KN6KI", 1500f, 1, 0), 1, "");
        ArrayList<Ft8Message> heard =
                new ArrayList<>(Arrays.asList(msg("N2JFD", "W9XYZ", "73")));
        GeneralVariables.treat73AsCQ = false;
        assertThat(signal.getNewTargetCallsign(heard)).isFalse();
        GeneralVariables.treat73AsCQ = true;
        assertThat(signal.getNewTargetCallsign(heard)).isTrue();
        assertCalling("W9XYZ");
    }
}
