package com.quickchat.app.data;

import androidx.annotation.NonNull;
import androidx.room.ColumnInfo;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

/** One chat per remote device (deviceId is stable across reconnects). */
@Entity(tableName = "chats")
public class ChatEntity {
    @PrimaryKey
    @NonNull
    public String deviceId = "";
    public String name;
    public String lastMessage;
    public long lastTime;
    public int unread;
    /** Name the remote phone advertises (used to detect the same phone coming back). */
    public String remoteName;
    /** Pinned chats stay on top of the list. */
    public boolean pinned;
    /** Temporary group chat (deviceId = "grp:" + group id). Its messages stay on the phone after the group ends. */
    @ColumnInfo(defaultValue = "0")
    public boolean isGroup;
}
