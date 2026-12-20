package com.quickchat.app.data;

import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

@Entity(tableName = "messages", indices = {@Index("deviceId"), @Index("payloadId")})
public class MessageEntity {
    public static final int TEXT = 0, FILE = 1, VOICE = 2, FOLDER = 3;
    /** mime used by folder messages (fileName = folder name, size = total bytes, uri = saved folder path). */
    public static final String FOLDER_MIME = "inode/directory";
    public static final int IN_PROGRESS = 0, DONE = 1, FAILED = 2;

    @PrimaryKey(autoGenerate = true)
    public long id;
    public String deviceId;
    public boolean incoming;
    public int type;
    public String text;
    public String fileName;
    public String mime;
    public long size;
    public String uri;
    public int progress;
    public int status;
    public long time;
    public long payloadId;

    /** Same on both phones (created by the sender). */
    public String uid;
    /** Private copy of the image / video preview. Stays even if the original file is deleted. */
    public String thumb;
    /** Legacy reply columns: no longer used (kept only so existing databases still match the schema). */
    public String replyUid;
    public String replyText;
    @ColumnInfo(defaultValue = "0")
    public boolean replyIncoming;
    /**
     * Read receipts.
     * Outgoing: 0 = sent, 1 = delivered to the other phone, 2 = read.
     * Incoming: 0 = not seen yet, 1 = seen here but "read" not told to the sender yet, 2 = sender told (or old message).
     */
    @ColumnInfo(defaultValue = "0")
    public int receipt;

    /** Folder messages only: number of files inside the folder. */
    @ColumnInfo(defaultValue = "0")
    public int fileCount;

    /** Group chats only: name of the member who wrote the message (null in normal chats). */
    public String senderName;
    /** Group chats only: device id of the member who wrote the message. */
    public String senderId;
    /** Legacy reply column (unused). */
    public String replyWho;
}
