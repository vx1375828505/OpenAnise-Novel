package com.ai.assistance.quro.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.ai.assistance.quro.agent.runtime.AgentBusInboxEntity
import com.ai.assistance.quro.agent.runtime.AgentBusOutboxEntity
import com.ai.assistance.quro.agent.runtime.AgentCheckpointEntity
import com.ai.assistance.quro.agent.runtime.AgentEntity
import com.ai.assistance.quro.agent.runtime.AgentEventEntity
import com.ai.assistance.quro.agent.runtime.AgentMessageEntity
import com.ai.assistance.quro.agent.runtime.AgentRuntimeDao
import com.ai.assistance.quro.agent.runtime.AgentTaskEntity

@Database(
    entities = [
        ChatSessionEntity::class,
        MessageEntity::class,
        CompactMarkerEntity::class,
        WebAppShortcutEntity::class,
        FolderEntity::class,
        // S0 persistent agent runtime: additive tables only. The five entities
        // below are new in v15 and no existing column is touched.
        AgentEntity::class,
        AgentTaskEntity::class,
        AgentMessageEntity::class,
        AgentCheckpointEntity::class,
        AgentEventEntity::class,
        // S1 durable bus: additive tables only, v16.
        AgentBusOutboxEntity::class,
        AgentBusInboxEntity::class,
    ],
    version = 19,
    // [T-android-downgrade-compat] Kept ON so MigrationTestHelper and CI can
    // validate every migration (and its downgrade counterpart) against the
    // committed schema json. Without it the upgrade/downgrade chain has no
    // automated check at all and only a real device install can catch a break.
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao
    abstract fun webAppShortcutDao(): WebAppShortcutDao

    /** S0 persistent runtime writes (see com.ai.assistance.quro.agent.runtime.AgentTaskPersistence). */
    abstract fun agentRuntimeDao(): AgentRuntimeDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN last_message TEXT")
                db.execSQL("ALTER TABLE sessions ADD COLUMN model_binding TEXT")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN reasoning_content TEXT")
            }
        }

        /**
         * compact_markers: add Phase-A id-first boundary columns. The legacy
         * sort_order columns stay for backfill; when both are present the
         * id-first fields win on lookup (see ChatDao.latestCompactMarker).
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE compact_markers ADD COLUMN first_kept_message_id TEXT")
                db.execSQL("ALTER TABLE compact_markers ADD COLUMN last_compacted_message_id TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_compact_markers_first_kept_message_id ON compact_markers(first_kept_message_id)")
            }
        }

        /**
         * T239: per-session thinking-mode override. Nullable so existing
         * sessions transparently keep "unset" semantics; only sessions where
         * the user explicitly chooses a level start storing a non-null value.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN thinking_override TEXT")
            }
        }

        /**
         * T-pwa-1: pwa_shortcuts table backs the home-screen PWA pinning
         * flow. Pure additive migration — no existing entity is modified
         * and no data is rewritten.
         *
         * Superseded by MIGRATION_8_9 below (Pwa → WebApp rename); kept
         * here so users who already migrated from <=6 land on a
         * consistent state before the rename runs.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS pwa_shortcuts (
                        id TEXT NOT NULL PRIMARY KEY,
                        html_path TEXT NOT NULL,
                        path_scope TEXT NOT NULL,
                        scope_context TEXT,
                        title TEXT NOT NULL,
                        icon_ref TEXT NOT NULL,
                        icon_cache_path TEXT,
                        created_at INTEGER NOT NULL,
                        source_session_id TEXT
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * compact_markers: add `version` column for marker schema versioning.
         * Mirrors iOS Phase v2 — version=1 = legacy multi-field model,
         * version=2 = simplified id-only anchor model. Existing rows default
         * to 1 so legacy resolution code keeps running for them.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE compact_markers ADD COLUMN version INTEGER NOT NULL DEFAULT 1")
            }
        }

        /**
         * Pwa → WebApp rename: copy every row from `pwa_shortcuts` into a
         * new `webapp_shortcuts` table with identical schema, then drop
         * the old table. Row contents (UUIDs, html paths, icon refs) are
         * preserved verbatim — only the table name changes — so existing
         * in-app shortcut lists keep showing the same entries.
         *
         * Note: pinned launcher icons created before this rename still
         * carry the old `ACTION_OPEN_PWA` intent action and will be dead
         * after the upgrade (manifest no longer registers it). The user
         * has to re-pin from inside the app. Per
         * `feedback_no_destructive_git` we do NOT silently delete data —
         * the DB row stays, only the launcher-side icon dies.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS webapp_shortcuts (
                        id TEXT NOT NULL PRIMARY KEY,
                        html_path TEXT NOT NULL,
                        path_scope TEXT NOT NULL,
                        scope_context TEXT,
                        title TEXT NOT NULL,
                        icon_ref TEXT NOT NULL,
                        icon_cache_path TEXT,
                        created_at INTEGER NOT NULL,
                        source_session_id TEXT
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO webapp_shortcuts (
                        id, html_path, path_scope, scope_context, title,
                        icon_ref, icon_cache_path, created_at, source_session_id
                    )
                    SELECT
                        id, html_path, path_scope, scope_context, title,
                        icon_ref, icon_cache_path, created_at, source_session_id
                    FROM pwa_shortcuts
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE IF EXISTS pwa_shortcuts")
            }
        }

        /**
         * [T-error-persist-android] messages.error_info — persist the terminal
         * error sticker on an assistant turn so the inline error survives a
         * session reload (mirrors iOS messages.error_info). Pure additive,
         * nullable column; existing rows read back NULL (= no error). No data
         * rewrite.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN error_info TEXT")
            }
        }

        /**
         * [T-android-session-grouping] Session groups. Adds the `folders` table
         * and `sessions.folder_id`.
         *
         * Purely additive: existing sessions read back `folder_id = NULL`
         * (= ungrouped), which is exactly the pre-migration behaviour, so no
         * data is rewritten and a downgrade loses only the grouping.
         *
         * `folder_id` carries NO foreign key on purpose — an id pointing at a
         * group that is not present locally must render as ungrouped rather
         * than fail a constraint (see ChatSessionEntity.folderId). The index is
         * plain and non-unique: many sessions share one group.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS folders (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        icon TEXT,
                        color TEXT,
                        origin TEXT NOT NULL DEFAULT 'manual',
                        sort_index INTEGER NOT NULL DEFAULT 0,
                        pinned_at INTEGER,
                        description TEXT,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL("ALTER TABLE sessions ADD COLUMN folder_id TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_sessions_folder_id ON sessions(folder_id)")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // sessions: add iOS-parity columns
                db.execSQL("ALTER TABLE sessions ADD COLUMN source TEXT")
                db.execSQL("ALTER TABLE sessions ADD COLUMN memory_enabled INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE sessions ADD COLUMN pinned_at INTEGER")
                db.execSQL("ALTER TABLE sessions ADD COLUMN edit_count INTEGER NOT NULL DEFAULT 0")

                // messages: add iOS-parity columns
                db.execSQL("ALTER TABLE messages ADD COLUMN stream_interrupt_count INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN updated_at INTEGER")

                // compact_markers: new table mirroring iOS
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS compact_markers (
                        id TEXT NOT NULL PRIMARY KEY,
                        session_id TEXT NOT NULL,
                        summary TEXT NOT NULL,
                        first_kept_sort_order INTEGER NOT NULL,
                        compacted_count INTEGER NOT NULL,
                        created_at INTEGER NOT NULL,
                        ui_boundary_sort_order INTEGER,
                        boundary_message_id TEXT,
                        FOREIGN KEY (session_id) REFERENCES sessions(id) ON DELETE CASCADE
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_compact_markers_session_id ON compact_markers(session_id)")
            }
        }

        /**
         * [T-token-attribution-snapshot] Per-message model attribution.
         *
         * Four nullable columns, no DEFAULT. `ADD COLUMN` is an O(1) metadata
         * change in SQLite — existing rows are untouched and simply read NULL,
         * which is the signal the Usage page uses to mark a row "estimated"
         * rather than "measured". A `NOT NULL DEFAULT ''` would make old rows
         * indistinguishable from new ones that genuinely have no model.
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN model_id TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN model_display_name TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN provider_type TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN provider_instance_id TEXT")
            }
        }

        /**
         * [T-android-downgrade-compat] Downgrade 12 → 11. Deliberately a NO-OP.
         *
         * ## Why this exists
         *
         * Room resolves a downgrade by calling `onUpgrade(from, to)` and
         * looking for a migration path; when none exists it consults
         * `isMigrationRequired`, which either throws or — with a destructive
         * fallback enabled — calls `dropAllTables`. We enable no fallback, so
         * before this migration existed, installing an older build on top of a
         * newer database threw `IllegalStateException` at first DB access and
         * the app could not start at all. Data survived on disk, but the user
         * experience was "the app is broken".
         *
         * Registering any 12 → 11 path is enough for Room to proceed; it does
         * not inspect what the migration does. So the cheapest correct answer
         * is to do nothing and let the four extra columns stay.
         *
         * ## Why NOT `DROP COLUMN`
         *
         * Dropping would genuinely delete the attribution captured by the
         * newer build, so a user who downgrades to look at something and then
         * upgrades back would silently lose it — violating the "no data loss"
         * constraint this whole mechanism exists to uphold. Keeping the
         * columns costs a few dozen bytes per row and makes the round trip
         * lossless. (`ALTER TABLE ... DROP COLUMN` also needs SQLite 3.35+ /
         * API 34+, and a full table rebuild below that.)
         *
         * ## Why leaving the columns is safe for the older build
         *
         * - Room's generated DAOs bind by column NAME, never by position.
         * - Room's schema validation checks that every column the entity
         *   REQUIRES exists; extra columns in the table are ignored.
         * - `SELECT *` is likewise resolved by name.
         * - The one place this codebase reads a cursor positionally
         *   (`VoiceCorrectionDb`, `ConfigAuditLog`) uses explicit column lists
         *   in separate databases, so the projection is fixed regardless.
         * - Old `INSERT` statements omit the new columns, which is fine
         *   precisely because they are nullable with no DEFAULT.
         *
         * ## Scope
         *
         * This pattern generalises to ADD COLUMN / ADD TABLE / ADD INDEX. It
         * does NOT cover renames, drops, type changes, or changes to the
         * MEANING of existing data (Room cannot detect the last one at all).
         * Those need a real reverse migration — or the version pre-check in
         * [com.ai.assistance.quro.data.db.DatabaseVersionGuard], which is the
         * backstop for exactly this case.
         */
        val MIGRATION_12_11 = object : Migration(12, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Intentionally empty. See the doc comment above — the four
                // columns added by MIGRATION_11_12 are left in place.
            }
        }

        /**
         * [T-p1-delegate-task] Child-session ownership: `parent_session_id` +
         * `parent_tool_use_id` on `sessions` (design v4 §3.1). Two nullable
         * TEXT columns, no DEFAULT, no index — children are only ever
         * enumerated on parent delete, and the sessions table is small.
         * Existing rows read NULL = "top-level session", which is exactly what
         * they are.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN parent_session_id TEXT")
                db.execSQL("ALTER TABLE sessions ADD COLUMN parent_tool_use_id TEXT")
            }
        }

        /**
         * [T-p1-delegate-task] Same no-op downgrade contract as
         * [MIGRATION_12_11]: the two columns stay; a build that does not know
         * them ignores them (Room binds by name) and simply shows child
         * sessions in its home list with their `Helper · …` title prefix —
         * the documented skew behaviour (§3.3), not data loss.
         */
        val MIGRATION_13_12 = object : Migration(13, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Intentionally empty — see above.
            }
        }

        /**
         * [T-android-moveto-perf] Index `sessions.updated_at`.
         *
         * Every session listing orders by this column; with no index SQLite
         * scans the whole table and sorts, which is what made the "Move to"
         * sheet visibly pause on large histories.
         *
         * The index name and column list must match what Room derives from the
         * entity's @Index EXACTLY — Room validates the live schema on open and
         * aborts with IllegalStateException on any difference. In particular
         * this is `(updated_at)`, not `(updated_at DESC)`: Room's annotation
         * cannot express a sort order, and SQLite reads a B-tree index in
         * either direction anyway.
         */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_sessions_updated_at " +
                        "ON sessions(updated_at)",
                )
            }
        }

        /**
         * [T-android-moveto-perf] Downgrade counterpart of [MIGRATION_13_14].
         *
         * This one is NOT a no-op, unlike the ADD COLUMN downgrades above. An
         * older build's entity does not declare index_sessions_updated_at, and
         * Room's open-time validation rejects an index it finds on disk but
         * does not expect just as firmly as one that is missing — leaving it in
         * place would make the older build fail to start. Dropping an index
         * destroys no data (it is derived entirely from the column), so unlike
         * DROP COLUMN this is safe to undo; re-upgrading simply recreates it.
         */
        val MIGRATION_14_13 = object : Migration(14, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS index_sessions_updated_at")
            }
        }

        /**
         * S0 persistent agent runtime: v14 → v15.
         *
         * Purely additive. Five new tables and nothing else — `sessions`,
         * `messages`, `compact_markers`, `folders` and `webapp_shortcuts` are
         * not touched, so an upgrade cannot rewrite or lose existing chat data.
         *
         * SQL below is a column-for-column copy of the five entities in
         * `com.ai.assistance.quro.agent.runtime`; every NOT NULL column has no
         * SQL DEFAULT because the entities declare no `defaultValue`. Room
         * validates the live schema against the entities on open, so any drift
         * between this block and those declarations aborts startup rather than
         * going unnoticed. Index names follow Room's derived form exactly.
         *
         * `CREATE TABLE IF NOT EXISTS` is deliberate: it makes the migration
         * re-runnable if a process dies midway and Room retries.
         */
        /**
         * S1: durable agent bus. Purely additive — the five S0 tables and every
         * pre-existing chat table are untouched.
         *
         * `agent_bus_outbox` holds at-least-once envelopes (state/attempts drive
         * retry and dead-lettering); `agent_bus_inbox` is the consumer
         * idempotency ledger keyed by (msg_id, consumer).
         */
        /**
         * S2: the roster becomes read/write. Additive columns on `agents` only
         * (no table rewrite, no S0/S1 table touched); existing rows become an
         * idle helper with an empty capability list.
         */
        /**
         * S4: checkpoints get an agent identity so (agent_id, task_id, seq) is
         * the idempotent key. Additive column + unique index only.
         */
        /**
         * S5: one trace id threaded bus → turn → checkpoint. Additive nullable
         * columns only.
         */
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE agent_bus_outbox ADD COLUMN trace_id TEXT")
                db.execSQL("ALTER TABLE agent_checkpoints ADD COLUMN trace_id TEXT")
            }
        }

        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE agent_checkpoints ADD COLUMN agent_id TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_agent_checkpoints_agent_task_seq " +
                        "ON agent_checkpoints(agent_id, task_id, seq)",
                )
            }
        }

        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE agents ADD COLUMN role TEXT NOT NULL DEFAULT 'helper'")
                db.execSQL("ALTER TABLE agents ADD COLUMN capabilities TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE agents ADD COLUMN home_session_id TEXT")
                db.execSQL("ALTER TABLE agents ADD COLUMN state TEXT NOT NULL DEFAULT 'idle'")
                db.execSQL("ALTER TABLE agents ADD COLUMN heartbeat_at INTEGER")
                db.execSQL("ALTER TABLE agents ADD COLUMN restart_count INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE agents ADD COLUMN resident INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS agent_bus_outbox (
                        msg_id TEXT NOT NULL PRIMARY KEY,
                        correlation_id TEXT NOT NULL,
                        from_agent TEXT NOT NULL,
                        to_agent TEXT NOT NULL,
                        task_id TEXT,
                        kind TEXT NOT NULL,
                        payload_json TEXT NOT NULL,
                        state TEXT NOT NULL,
                        attempts INTEGER NOT NULL,
                        max_attempts INTEGER NOT NULL,
                        last_error TEXT,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL,
                        delivered_at INTEGER
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_bus_outbox_correlation_id ON agent_bus_outbox(correlation_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_bus_outbox_state ON agent_bus_outbox(state)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_bus_outbox_to_agent ON agent_bus_outbox(to_agent)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_bus_outbox_state_created_at ON agent_bus_outbox(state, created_at)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS agent_bus_inbox (
                        msg_id TEXT NOT NULL,
                        consumer TEXT NOT NULL,
                        consumed_at INTEGER NOT NULL,
                        PRIMARY KEY(msg_id, consumer)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS agents (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        description TEXT NOT NULL,
                        instructions TEXT NOT NULL,
                        model_group_id TEXT,
                        thinking_level_override TEXT,
                        is_built_in INTEGER NOT NULL,
                        sort_order INTEGER NOT NULL,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agents_name ON agents(name)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS agent_tasks (
                        id TEXT NOT NULL PRIMARY KEY,
                        correlation_id TEXT NOT NULL,
                        parent_session_id TEXT,
                        run_session_id TEXT,
                        parent_tool_use_id TEXT,
                        title TEXT NOT NULL,
                        label TEXT,
                        origin TEXT NOT NULL,
                        trigger_kind TEXT NOT NULL,
                        trigger_json TEXT NOT NULL,
                        target_kind TEXT NOT NULL,
                        target_session_id TEXT,
                        target_message_id TEXT,
                        agent_name TEXT,
                        prompt TEXT,
                        then_kind TEXT NOT NULL,
                        then_template TEXT,
                        state TEXT NOT NULL,
                        priority INTEGER NOT NULL,
                        attempts INTEGER NOT NULL,
                        max_attempts INTEGER,
                        deadline_at INTEGER,
                        fired_count INTEGER NOT NULL,
                        remaining INTEGER,
                        progress_level TEXT NOT NULL,
                        model_origin TEXT,
                        tier_used TEXT,
                        summary_line TEXT,
                        was_resumed INTEGER NOT NULL,
                        result_text TEXT,
                        last_error TEXT,
                        created_at INTEGER NOT NULL,
                        updated_at INTEGER NOT NULL,
                        started_at INTEGER,
                        finished_at INTEGER
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_tasks_correlation_id ON agent_tasks(correlation_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_tasks_state ON agent_tasks(state)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_tasks_parent_session_id ON agent_tasks(parent_session_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_tasks_run_session_id ON agent_tasks(run_session_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_tasks_deadline_at ON agent_tasks(deadline_at)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS agent_messages (
                        id TEXT NOT NULL PRIMARY KEY,
                        task_id TEXT NOT NULL,
                        role TEXT NOT NULL,
                        content TEXT NOT NULL,
                        seq INTEGER NOT NULL,
                        token_usage TEXT,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_messages_task_id ON agent_messages(task_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_messages_task_id_seq ON agent_messages(task_id, seq)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS agent_checkpoints (
                        id TEXT NOT NULL PRIMARY KEY,
                        task_id TEXT NOT NULL,
                        seq INTEGER NOT NULL,
                        kind TEXT NOT NULL,
                        payload_json TEXT NOT NULL,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_checkpoints_task_id ON agent_checkpoints(task_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_checkpoints_task_id_seq ON agent_checkpoints(task_id, seq)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS agent_events (
                        id TEXT NOT NULL PRIMARY KEY,
                        task_id TEXT NOT NULL,
                        correlation_id TEXT,
                        type TEXT NOT NULL,
                        payload_json TEXT,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_events_task_id ON agent_events(task_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_events_correlation_id ON agent_events(correlation_id)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_agent_events_created_at ON agent_events(created_at)")
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "minis.db"
                )
                    // MIGRATION_12_11 is the downgrade counterpart of
                    // MIGRATION_11_12 — registering it is what lets an older
                    // build open a newer database instead of failing to start.
                    .addMigrations(
                        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
                        MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
                        MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_12, MIGRATION_12_11,
                        MIGRATION_13_14, MIGRATION_14_13,
                        MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18,
                        MIGRATION_18_19,
                    )
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
