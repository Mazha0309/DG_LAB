package online.kbpf.dg_lab.protocol;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DgLabV4ProtocolTest {
    @Test
    void buildsOfficialApp4PairingUrl() {
        assertEquals(
                "https://dungeon-lab.cn/s/?v=1&action=socket&url="
                        + "ws%3A%2F%2F192.168.1.72%3A9999%2F%3Ftid%3Dabc-123",
                DgLabV4Protocol.pairingQrUrl("192.168.1.72", 9999, "abc-123")
        );
    }

    @Test
    void buildsOfficialRelayPairingUrl() {
        String socketUrl = DgLabV4Protocol.relaySocketUrl("abc-123");
        assertEquals("wss://trex.dungeon-lab.cn/v4?tid=abc-123", socketUrl);
        assertEquals(
                "https://dungeon-lab.cn/s/?v=1&action=socket&url="
                        + "wss%3A%2F%2Ftrex.dungeon-lab.cn%2Fv4%3Ftid%3Dabc-123",
                DgLabV4Protocol.pairingQrUrl(socketUrl)
        );
    }

    @Test
    void readsTidWithoutTreatingLegacyPathsAsV4() {
        DgLabV4Protocol.TargetQuery v4 = DgLabV4Protocol.targetQuery("/v4/?foo=1&tid=abc%20123");
        assertTrue(v4.present());
        assertEquals("abc 123", v4.value());

        DgLabV4Protocol.TargetQuery v3 = DgLabV4Protocol.targetQuery("/legacy-controller-id");
        assertFalse(v3.present());
    }

    @Test
    void buildsV4AttachFrames() {
        assertEquals(
                JsonParser.parseString("{\"type\":\"hello\",\"clientId\":\"app-id\"}"),
                DgLabV4Protocol.hello("app-id")
        );
        assertEquals(
                JsonParser.parseString("{\"type\":\"controller_attached\",\"clientId\":\"controller-id\"}"),
                DgLabV4Protocol.controllerAttached("controller-id")
        );
    }

    @Test
    void buildsForwardedDeviceOperation() {
        JsonObject expected = JsonParser.parseString("""
                {
                  "type": "message",
                  "data": {
                    "t": "req",
                    "reqId": "mc-1",
                    "m": "device.op",
                    "data": {
                      "s": "slot-a",
                      "t": 3,
                      "c": 0,
                      "p": 1,
                      "v": 5
                    }
                  }
                }
                """).getAsJsonObject();

        assertEquals(expected, DgLabV4Protocol.addIntensity("mc-1", "slot-a", 0, 5));
    }

    @Test
    void targetsForwardedOperationForRelayClient() {
        JsonObject operation = DgLabV4Protocol.addIntensity("mc-2", "slot-a", 1, 7);
        JsonObject targeted = DgLabV4Protocol.relayTarget(operation, "app-id");

        assertEquals("message", targeted.get("type").getAsString());
        assertEquals("app-id", targeted.get("clientId").getAsString());
        assertEquals(operation.get("data"), targeted.get("data"));
        assertFalse(operation.has("clientId"));
        assertThrows(
                IllegalArgumentException.class,
                () -> DgLabV4Protocol.relayTarget(new JsonObject(), "app-id")
        );
    }

    @Test
    void convertsExistingModWaveformToV4Frames() {
        JsonArray frames = DgLabV4Protocol.parseWaveformFrames(
                "\"0a0a0a0a64646464\",\"0A0A0A0A00000000\""
        );
        assertEquals(
                JsonParser.parseString("[\"0A0A0A0A64646464\",\"0A0A0A0A00000000\"]"),
                frames
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> DgLabV4Protocol.parseWaveformFrames("\"not-hex\"")
        );
    }
}
