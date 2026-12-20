package com.quickchat.app.data;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.Query;

import java.util.List;

@Dao
public interface MessageDao {
    @Query("SELECT * FROM messages WHERE deviceId = :id ORDER BY time ASC, id ASC")
    LiveData<List<MessageEntity>> observe(String id);

    /** Only the newest :limit messages (oldest first) - keeps huge chats fast. */
    @Query("SELECT * FROM (SELECT * FROM messages WHERE deviceId = :id ORDER BY time DESC, id DESC LIMIT :limit) ORDER BY time ASC, id ASC")
    LiveData<List<MessageEntity>> observeLast(String id, int limit);

    @Query("SELECT * FROM messages WHERE deviceId = :id")
    List<MessageEntity> allFor(String id);

    /** Finished files of a chat, oldest first (the viewer keeps only the pictures / videos: gallery swipe). */
    @Query("SELECT * FROM messages WHERE deviceId = :id AND type = 1 AND status = 1 AND uri IS NOT NULL ORDER BY time ASC, id ASC")
    List<MessageEntity> doneFilesFor(String id);

    @Insert
    long insert(MessageEntity m);

    @Query("SELECT * FROM messages WHERE payloadId = :pid AND payloadId <> 0 LIMIT 1")
    MessageEntity byPayload(long pid);

    @Query("UPDATE messages SET payloadId = :pid WHERE id = :id")
    void setPayload(long id, long pid);

    @Query("UPDATE messages SET progress = :p WHERE id = :id")
    void setProgress(long id, int p);

    @Query("UPDATE messages SET status = :s, progress = :p, uri = :uri WHERE id = :id")
    void finish(long id, int s, int p, String uri);

    @Query("UPDATE messages SET status = 2 WHERE status = 0")
    void failAllPending();

    /** Payload ids of received files that never finished (cancelled / failed): their temp file is garbage. */
    @Query("SELECT payloadId FROM messages WHERE incoming = 1 AND status = 2 AND payloadId <> 0 AND uri IS NULL")
    java.util.List<Long> failedIncomingPayloads();

    @Query("UPDATE messages SET status = 2 WHERE status = 0 AND deviceId = :id")
    void failPending(String id);

    /** Every received file payload id this phone ever stored (leftover candidates; active ones are excluded by the caller). */
    @Query("SELECT payloadId FROM messages WHERE incoming = 1 AND payloadId <> 0")
    java.util.List<Long> allIncomingPayloadIds();

    /** Received files that are still moving / being saved right now. */
    @Query("SELECT payloadId FROM messages WHERE incoming = 1 AND status = 0 AND payloadId <> 0")
    java.util.List<Long> activeIncomingPayloadIds();

    @Query("SELECT payloadId FROM messages WHERE incoming = 1 AND status = 0 AND payloadId <> 0 AND deviceId = :id")
    java.util.List<Long> activeIncomingPayloadIds(String id);

    /** > 0 while any file is being sent or received (drives the Settings clean-up button). */
    @Query("SELECT COUNT(*) FROM messages WHERE status = 0 AND type <> 0")
    LiveData<Integer> activeFileCount();

    @Query("DELETE FROM messages WHERE deviceId = :id")
    void deleteFor(String id);

    @Query("UPDATE messages SET deviceId = :to WHERE deviceId = :from")
    void moveAll(String from, String to);

    /** Files, voice notes and links (anything that is not plain text) for the Media screen. */
    @Query("SELECT * FROM messages WHERE deviceId = :id AND (type <> 0 OR text LIKE '%http://%' OR text LIKE '%https://%' OR text LIKE '%www.%') ORDER BY time DESC, id DESC")
    LiveData<List<MessageEntity>> observeShared(String id);

    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    List<MessageEntity> byIds(List<Long> ids);

    @Query("DELETE FROM messages WHERE id IN (:ids)")
    void deleteIds(List<Long> ids);

    @Query("SELECT * FROM messages WHERE deviceId = :id AND uid = :uid LIMIT 1")
    MessageEntity byUid(String id, String uid);

    /** How many messages of this chat are the given one or newer (= the page size needed to show it). */
    @Query("SELECT COUNT(*) FROM messages WHERE deviceId = :id AND (time > :t OR (time = :t AND id >= :mid))")
    int countFrom(String id, long t, long mid);

    @Query("SELECT * FROM messages WHERE deviceId = :id ORDER BY time DESC, id DESC LIMIT 1")
    MessageEntity lastOf(String id);

    @Query("UPDATE messages SET thumb = :t WHERE id = :id")
    void setThumb(long id, String t);

    // ---- read receipts
    /** The other phone confirmed delivery / reading of one of MY messages (never lowers the state). */
    @Query("UPDATE messages SET receipt = :r WHERE deviceId = :dev AND uid = :uid AND incoming = 0 AND receipt < :r")
    void raiseReceipt(String dev, String uid, int r);

    @Query("UPDATE messages SET receipt = 2 WHERE deviceId = :dev AND incoming = 0 AND receipt < 2 AND uid IN (:uids)")
    void markReadByUids(String dev, List<String> uids);

    /** The chat is on screen: everything received so far counts as seen. */
    @Query("UPDATE messages SET receipt = 1 WHERE deviceId = :dev AND incoming = 1 AND receipt = 0")
    int markIncomingSeen(String dev);

    @Query("SELECT uid FROM messages WHERE deviceId = :dev AND incoming = 1 AND receipt = 1 AND uid IS NOT NULL")
    List<String> unsentReads(String dev);

    @Query("UPDATE messages SET receipt = 2 WHERE deviceId = :dev AND incoming = 1 AND receipt = 1")
    void markReadsSent(String dev);

    /**
     * Re-sync: the newest messages I have already seen (also those already reported). Sent again on connect /
     * when the chat is opened, so a "read" that got lost (link dropped, other phone not ready) is never missed.
     */
    @Query("SELECT uid FROM messages WHERE deviceId = :dev AND incoming = 1 AND receipt >= 1 AND uid IS NOT NULL "
            + "ORDER BY time DESC, id DESC LIMIT 60")
    List<String> recentSeenUids(String dev);

    /** A later message of mine was read, so every earlier one was read too (fixes a tick that was missed). */
    @Query("UPDATE messages SET receipt = 2 WHERE deviceId = :dev AND incoming = 0 AND receipt < 2 AND status = 1 "
            + "AND time <= (SELECT MAX(time) FROM messages WHERE deviceId = :dev AND incoming = 0 AND uid IN (:uids))")
    void markReadUpTo(String dev, List<String> uids);
}
