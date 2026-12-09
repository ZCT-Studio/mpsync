package yun.shan.mpsync;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import yun.shan.mpsync.config.MpConfig;
import yun.shan.mpsync.net.Net;
import yun.shan.mpsync.net.Proto;
import yun.shan.mpsync.room.QueueEntry;
import yun.shan.mpsync.room.Room;
import yun.shan.mpsync.room.Track;
import yun.shan.mpsync.support.FakePlatform;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 队列前瞻窗内直链随 {@code S_QUEUE} / {@code S_ROOM_STATE} 广播的契约：
 * 客户端 {@code MpRoomPrefetch} 靠队列里的新鲜直链在后台提前缓存即将播放的歌（含新插队的歌），
 * 而窗外条目继续只发纯元数据，避免长歌单在每一帧广播里反复携带整批签名直链。
 */
class RoomQueuePrefetchUrlTest {

    private static final long DURATION = 60_000L;

    private FakePlatform host;
    private MpConfig cfg;
    private Room room;
    private UUID owner;

    @BeforeEach
    void setUp() {
        host = new FakePlatform();
        Net.bind(host);

        cfg = new MpConfig();
        owner = host.addPlayer("房主");
        room = new Room(cfg, "r1", "ABCDE", owner, "房主", "测试房");
        Net.markCapable(owner);
    }

    private String urlOf(String songId) {
        return "https://m8c.music.126.net/" + songId + ".mp3";
    }

    private Track playable(String songId) {
        Track t = new Track("netease", songId);
        t.name = "曲目" + songId;
        t.durationMs = DURATION;
        t.adoptUrl(urlOf(songId), System.currentTimeMillis() + 600_000L, DURATION, cfg);
        assertTrue(t.hasFreshUrl(), "测试前提：这首歌有可用直链");
        return t;
    }

    private Track bare(String songId) {
        Track t = new Track("netease", songId);
        t.name = "裸曲" + songId;
        t.durationMs = DURATION;
        return t;
    }

    @Test
    void queueBroadcastAndSnapshotIncludeFreshUrlsOnlyWithinResolveLead() {
        cfg.queueResolveLead = 2;
        room.enqueue(owner, "房主", playable("1"), false); // 当前播放
        room.enqueue(owner, "房主", playable("2"), false); // 队列[0] 窗内
        room.enqueue(owner, "房主", playable("3"), false); // 队列[1] 窗内
        room.enqueue(owner, "房主", playable("4"), false); // 队列[2] 窗外

        JsonArray queue = host.last(Proto.S_QUEUE).getAsJsonArray("queue");
        assertEquals(3, queue.size());
        assertEquals(urlOf("2"), queue.get(0).getAsJsonObject().get("url").getAsString(),
                "前瞻窗第 1 首必须带直链");
        assertEquals(urlOf("3"), queue.get(1).getAsJsonObject().get("url").getAsString(),
                "前瞻窗第 2 首必须带直链，供客户端提前缓存");
        assertFalse(queue.get(2).getAsJsonObject().has("url"),
                "前瞻窗外只发纯元数据，避免长歌单每帧广播整批直链");

        JsonArray snapQueue = room.snapshot().getAsJsonObject("room").getAsJsonArray("queue");
        assertEquals(urlOf("2"), snapQueue.get(0).getAsJsonObject().get("url").getAsString());
        assertEquals(urlOf("3"), snapQueue.get(1).getAsJsonObject().get("url").getAsString());
        assertFalse(snapQueue.get(2).getAsJsonObject().has("url"));
    }

    @Test
    void queueUrlWindowFollowsQueueResolveLeadConfig() {
        cfg.queueResolveLead = 3;
        room.enqueue(owner, "房主", playable("1"), false);
        room.enqueue(owner, "房主", playable("2"), false);
        room.enqueue(owner, "房主", playable("3"), false);
        room.enqueue(owner, "房主", playable("4"), false);
        room.enqueue(owner, "房主", playable("5"), false);

        JsonArray queue = host.last(Proto.S_QUEUE).getAsJsonArray("queue");
        assertEquals(4, queue.size());
        assertTrue(queue.get(0).getAsJsonObject().has("url"));
        assertTrue(queue.get(1).getAsJsonObject().has("url"));
        assertTrue(queue.get(2).getAsJsonObject().has("url"));
        assertFalse(queue.get(3).getAsJsonObject().has("url"));
    }

    @Test
    void jumpTrackEntersWindowImmediatelyWithUrlAndPushesOldTailOut() {
        cfg.queueResolveLead = 2;
        room.enqueue(owner, "房主", playable("1"), false);
        room.enqueue(owner, "房主", playable("2"), false);
        room.enqueue(owner, "房主", playable("3"), false);

        // 新插一首歌到队首：应该立刻带直链广播，原队列第 2 首被挤出前瞻窗
        room.enqueue(owner, "房主", playable("99"), true);

        JsonArray queue = host.last(Proto.S_QUEUE).getAsJsonArray("queue");
        assertEquals(3, queue.size());
        assertEquals("99", queue.get(0).getAsJsonObject().get("songId").getAsString());
        assertEquals(urlOf("99"), queue.get(0).getAsJsonObject().get("url").getAsString());
        assertEquals("2", queue.get(1).getAsJsonObject().get("songId").getAsString());
        assertEquals(urlOf("2"), queue.get(1).getAsJsonObject().get("url").getAsString());
        assertEquals("3", queue.get(2).getAsJsonObject().get("songId").getAsString());
        assertFalse(queue.get(2).getAsJsonObject().has("url"));
    }

    @Test
    void bareTrackInWindowGetsUrlBroadcastOnceSupplied() {
        cfg.queueResolveLead = 2;
        room.enqueue(owner, "房主", playable("1"), false);
        room.enqueue(owner, "房主", playable("2"), false);
        QueueEntry bareEntry = room.enqueue(owner, "房主", bare("3"), false);

        JsonArray before = host.last(Proto.S_QUEUE).getAsJsonArray("queue");
        assertFalse(before.get(1).getAsJsonObject().has("url"), "尚未拿到直链时不许带 url");

        room.supplyUrl(owner, bareEntry.entryId, "netease", "3", urlOf("3"),
                System.currentTimeMillis() + 600_000L, DURATION, false);

        JsonArray after = host.last(Proto.S_QUEUE).getAsJsonArray("queue");
        assertEquals(urlOf("3"), after.get(1).getAsJsonObject().get("url").getAsString(),
                "回填新鲜直链后的队列广播必须立刻带上该曲直链");
    }

    @Test
    void publicRoomSummaryStillExposesNoQueueOrUrls() {
        room.enqueue(owner, "房主", playable("1"), false);
        room.enqueue(owner, "房主", playable("2"), false);

        JsonObject pub = room.publicJson();
        assertFalse(pub.has("url"));
        assertFalse(pub.has("next"));
    }
}
