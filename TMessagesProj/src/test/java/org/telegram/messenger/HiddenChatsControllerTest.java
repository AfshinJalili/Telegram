package org.telegram.messenger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class HiddenChatsControllerTest {

    @Test
    public void serializeAndParseDialogIds_roundTripsUsersGroupsChannelsAndSecretChats() {
        Set<Long> input = new HashSet<>(Arrays.asList(
                123456789L,        // user dialog
                -1001987654321L,   // supergroup / channel dialog
                -400123456L,       // legacy group dialog
                (1L << 32) | 42L   // encrypted secret chat dialog
        ));

        String serialized = HiddenChatsController.serializeDialogIds(input);
        Set<Long> parsed = HiddenChatsController.parseDialogIds(serialized);

        assertEquals(input, parsed);
    }

    @Test
    public void serializeDialogIds_deduplicatesSortsAndSkipsZeroAndNull() {
        String serialized = HiddenChatsController.serializeDialogIds(
                Arrays.asList(50L, null, 0L, -100L, 50L, 10L)
        );
        assertEquals("-100,10,50", serialized);
    }

    @Test
    public void parseDialogIds_ignoresEmptyMalformedAndZeroEntries() {
        Set<Long> parsed = HiddenChatsController.parseDialogIds(" , 0, abc, 42, -999, ");
        assertEquals(new HashSet<>(Arrays.asList(42L, -999L)), parsed);
        assertTrue(HiddenChatsController.parseDialogIds(null).isEmpty());
        assertTrue(HiddenChatsController.parseDialogIds("").isEmpty());
        assertEquals("", HiddenChatsController.serializeDialogIds(Collections.emptyList()));
    }

    @Test
    public void computePinHash_isDeterministicAndSaltSensitive() {
        byte[] saltA = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
        byte[] saltB = new byte[]{16, 15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1};

        String h1 = HiddenChatsController.computePinHash("2580", saltA);
        String h2 = HiddenChatsController.computePinHash("2580", saltA);
        String hDifferentPin = HiddenChatsController.computePinHash("2581", saltA);
        String hDifferentSalt = HiddenChatsController.computePinHash("2580", saltB);

        assertEquals(64, h1.length());
        assertEquals(h1, h2);
        assertNotEquals(h1, hDifferentPin);
        assertNotEquals(h1, hDifferentSalt);
        assertFalse(h1.isEmpty());
    }
}
