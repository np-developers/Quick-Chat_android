package com.quickchat.app.data;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

@Dao
public interface ChatDao {
    @Query("SELECT * FROM chats ORDER BY pinned DESC, lastTime DESC")
    LiveData<List<ChatEntity>> all();

    @Query("SELECT * FROM chats WHERE deviceId = :id")
    ChatEntity get(String id);

    @Query("SELECT * FROM chats WHERE deviceId = :id")
    LiveData<ChatEntity> observe(String id);

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    long insert(ChatEntity c);

    @Query("UPDATE chats SET name = :name WHERE deviceId = :id")
    void rename(String id, String name);

    @Query("UPDATE chats SET lastMessage = :m, lastTime = :t, unread = unread + :inc WHERE deviceId = :id")
    void touch(String id, String m, long t, int inc);

    @Query("UPDATE chats SET unread = 0 WHERE deviceId = :id")
    void clearUnread(String id);

    @Query("DELETE FROM chats WHERE deviceId = :id")
    void delete(String id);

    @Query("UPDATE chats SET remoteName = :n WHERE deviceId = :id")
    void setRemoteName(String id, String n);

    @Query("UPDATE chats SET pinned = :p WHERE deviceId IN (:ids)")
    void setPinned(List<String> ids, boolean p);

    @Query("SELECT * FROM chats")
    List<ChatEntity> allNow();

    @Query("UPDATE chats SET lastMessage = :m, lastTime = :t, unread = :u WHERE deviceId = :id")
    void setLast(String id, String m, long t, int u);
}
