package ee.knx.knx;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class KnxTunnelClientTest {

    @Test
    void classifiesInboundSequenceNumbersPerKnxNetIpSpec() {
        // Exact expected sequence -> process and ACK
        assertEquals(KnxTunnelClient.InboundSeqAction.PROCESS_AND_ACK,
                KnxTunnelClient.classifyInboundSequence(0, 0));
        assertEquals(KnxTunnelClient.InboundSeqAction.PROCESS_AND_ACK,
                KnxTunnelClient.classifyInboundSequence(42, 42));

        // Immediate previous sequence (including 255 -> 0 wrap) -> duplicate ACK only
        assertEquals(KnxTunnelClient.InboundSeqAction.DUPLICATE_ACK_ONLY,
                KnxTunnelClient.classifyInboundSequence(41, 42));
        assertEquals(KnxTunnelClient.InboundSeqAction.DUPLICATE_ACK_ONLY,
                KnxTunnelClient.classifyInboundSequence(255, 0));

        // Any other out-of-sequence value -> discard without ACK
        assertEquals(KnxTunnelClient.InboundSeqAction.DISCARD_NO_ACK,
                KnxTunnelClient.classifyInboundSequence(40, 42));
        assertEquals(KnxTunnelClient.InboundSeqAction.DISCARD_NO_ACK,
                KnxTunnelClient.classifyInboundSequence(43, 42));
        assertEquals(KnxTunnelClient.InboundSeqAction.DISCARD_NO_ACK,
                KnxTunnelClient.classifyInboundSequence(1, 0));
    }

    @Test
    void validatesKnxNetIpHeaderAndLength() {
        byte[] valid = new byte[] {0x06, 0x10, 0x04, 0x20, 0x00, 0x0A, 0x04, 0x01, 0x00, 0x00};
        assertTrue(KnxTunnelClient.hasValidHeader(valid, valid.length));
        assertFalse(KnxTunnelClient.hasValidHeader(valid, 5));
        assertFalse(KnxTunnelClient.hasValidHeader(valid, 9)); // totalLen=10 > pktLen=9

        byte[] badHeaderLen = valid.clone();
        badHeaderLen[0] = 0x05;
        assertFalse(KnxTunnelClient.hasValidHeader(badHeaderLen, badHeaderLen.length));

        byte[] badVersion = valid.clone();
        badVersion[1] = 0x20;
        assertFalse(KnxTunnelClient.hasValidHeader(badVersion, badVersion.length));
    }

    @Test
    void dispatchesInboundFramesStrictlyInFifoOrder() throws Exception {
        int count = 60;
        List<Integer> received = Collections.synchronizedList(new ArrayList<>(count));
        CountDownLatch allDone = new CountDownLatch(count);

        KnxTunnelClient client = new KnxTunnelClient(
                "127.0.0.1", 3671,
                frame -> {
                    received.add(frame.destination().sub());
                    allDone.countDown();
                },
                status -> {}
        );

        // Start client (workerThread may fail/backoff in background while dispatchThread drains frameQueue)
        try (client) {
            client.start();
            PhysicalAddress pa = PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x01);
            for (int i = 0; i < count; i++) {
                client.enqueueFrame(new CemiFrame(
                        CemiFrame.L_DATA_IND, false, pa,
                        new GroupAddress(5, 1, i),
                        CemiFrame.APCI_GROUP_WRITE, 1, new byte[0]));
            }
            assertTrue(allDone.await(3, TimeUnit.SECONDS), "All frames must be delivered");
            List<Integer> expected = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                expected.add(i);
            }
            assertEquals(expected, received);
        }
    }

    @Test
    void resetsReconnectBackoffOnlyAfterHealthyUnforcedSessions() {
        long start = 10_000_000_000L;
        long fiveSec = TimeUnit.SECONDS.toNanos(5L);

        assertTrue(KnxTunnelClient.shouldResetReconnectBackoff(false, start, start + fiveSec));
        assertTrue(KnxTunnelClient.shouldResetReconnectBackoff(false, start, start + fiveSec + 1));
        assertFalse(KnxTunnelClient.shouldResetReconnectBackoff(false, start, start + fiveSec - 1));
        assertFalse(KnxTunnelClient.shouldResetReconnectBackoff(true, start, start + fiveSec + 1_000_000_000L));
        assertFalse(KnxTunnelClient.shouldResetReconnectBackoff(false, 0L, start + fiveSec));
    }
}
