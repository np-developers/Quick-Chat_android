package com.quickchat.app.data;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;
import androidx.room.migration.Migration;
import androidx.sqlite.db.SupportSQLiteDatabase;

import androidx.annotation.NonNull;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Database(entities = {ChatEntity.class, MessageEntity.class}, version = 7, exportSchema = false)
public abstract class AppDb extends RoomDatabase {
    /** Worker threads run below the UI thread's priority, so a heavy load can never make scrolling stutter. */
    private static java.util.concurrent.ThreadFactory bg(String name, int prio) {
        return r -> {
            Thread t = new Thread(() -> {
                android.os.Process.setThreadPriority(prio);
                r.run();
            }, name);
            // a failed background job (bad file, odd message from the other phone ...) is logged, it never kills the app
            t.setUncaughtExceptionHandler((th, e) -> android.util.Log.e("QuickChat", "background job failed in " + th.getName(), e));
            return t;
        };
    }

    /** Single thread for all DB writes (keeps ordering). */
    public static final ExecutorService IO = Executors.newSingleThreadExecutor(bg("qc-io", 2));
    /** For heavy file copying / preparing files to send (max 4 at once, however many files are queued). */
    public static final ExecutorService COPY = Executors.newFixedThreadPool(4,
            bg("qc-copy", android.os.Process.THREAD_PRIORITY_BACKGROUND));
    /** Picture / video previews and voice durations (max 2 at once). */
    public static final ExecutorService THUMB = Executors.newFixedThreadPool(2,
            bg("qc-thumb", android.os.Process.THREAD_PRIORITY_BACKGROUND));

    private static final Migration MIGRATION_1_2 = new Migration(1, 2) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE chats ADD COLUMN remoteName TEXT");
        }
    };

    private static final Migration MIGRATION_2_3 = new Migration(2, 3) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN uid TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN thumb TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN replyUid TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN replyText TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN replyIncoming INTEGER NOT NULL DEFAULT 0");
        }
    };

    private static final Migration MIGRATION_3_4 = new Migration(3, 4) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE chats ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0");
        }
    };

    private static final Migration MIGRATION_4_5 = new Migration(4, 5) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN receipt INTEGER NOT NULL DEFAULT 0");
            // old received messages: nothing to tell the sender about
            db.execSQL("UPDATE messages SET receipt = 2 WHERE incoming = 1");
        }
    };

    private static final Migration MIGRATION_5_6 = new Migration(5, 6) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN fileCount INTEGER NOT NULL DEFAULT 0");
        }
    };

    private static final Migration MIGRATION_6_7 = new Migration(6, 7) {
        @Override
        public void migrate(@NonNull SupportSQLiteDatabase db) {
            db.execSQL("ALTER TABLE messages ADD COLUMN senderName TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN senderId TEXT");
            db.execSQL("ALTER TABLE messages ADD COLUMN replyWho TEXT");
            db.execSQL("ALTER TABLE chats ADD COLUMN isGroup INTEGER NOT NULL DEFAULT 0");
        }
    };

    private static volatile AppDb instance;

    public abstract ChatDao chats();

    public abstract MessageDao messages();

    public static AppDb get(Context c) {
        if (instance == null) {
            synchronized (AppDb.class) {
                if (instance == null) {
                    instance = Room.databaseBuilder(c.getApplicationContext(), AppDb.class, "quickchat.db")
                            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                            .fallbackToDestructiveMigrationOnDowngrade().build();
                }
            }
        }
        return instance;
    }
}
