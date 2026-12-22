package com.tayyab.blooddonation.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.tayyab.blooddonation.model.BloodRequest
import com.tayyab.blooddonation.model.Camp
import com.tayyab.blooddonation.model.CampAttendance
import com.tayyab.blooddonation.model.ContactDetail
import com.tayyab.blooddonation.model.Donation
import com.tayyab.blooddonation.model.Donor
import com.tayyab.blooddonation.model.Movement
import com.tayyab.blooddonation.model.Offer
import com.tayyab.blooddonation.model.AppointmentBooking
import com.tayyab.blooddonation.model.AppointmentSlot
import com.tayyab.blooddonation.model.Report
import com.tayyab.blooddonation.model.StatusEvent
import com.tayyab.blooddonation.model.UserAccount
import com.tayyab.blooddonation.model.Verification
import com.tayyab.blooddonation.util.AppointmentRules
import com.tayyab.blooddonation.util.BloodCompatibility
import com.tayyab.blooddonation.util.Session
import com.tayyab.blooddonation.util.StatusTimeline
import com.tayyab.blooddonation.util.VerificationRules
import java.time.LocalDate

class DbHelper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "blood_donation.db"
        // v3 (v1.4): adds the seeded manager row for the Supabase Auth
        // manager login. Existing installs upgrade without losing data
        // (see onUpgrade).
        // v7: the seeded Auth-manager address moved to the project's real
        // manager email.
        // v8: seeding is gone entirely. Every account is a Supabase Auth
        // account, and the manager role comes from the JWT's app_metadata —
        // a row on this phone no longer grants anything. The local-only
        // "manager" demo row is deleted here.
        // v4: donations.donor_id gains ON DELETE CASCADE. SQLite cannot alter
        // a constraint, so the v3 -> v4 step rebuilds the donations table and
        // copies every row across (additive: no data is dropped).
        // v5: local password hashes move from SHA-256 to PBKDF2 (see Session).
        // Old hashes cannot be re-derived, so the seeded demo accounts are
        // rewritten here and every other account is upgraded at its next
        // online sign-in.
        // v6: P2P. requests gains requester_id/city/fulfilled_by/needed_by;
        // donors gains auth_id/available_to_donate; three new tables
        // (offers, contact_details, reports). All additive — onUpgrade runs
        // ALTER TABLE ADD COLUMN and CREATE TABLE, so no existing data is
        // dropped and legacy manager rows keep a null requester_id.
        // v9 (Phase 2): request_status_history, for the status timeline.
        // CREATE TABLE only — no existing row is touched or dropped.
        // v10 (Phase 3): camps, camp_attendance, appointment_slots,
        // appointment_bookings, donor_verifications, stock_movements. All CREATE
        // TABLE — additive, no existing row is touched or dropped.
        // v11: indexes on high-traffic foreign-key columns.
        // v12: indexes on requests.requester_id, requests.status,
        // donations.date — queried by the browse/filter/report paths.
        private const val DB_VERSION = 12

        /**
         * Explicit column lists. `SELECT *` plus positional access silently
         * shifts every field the moment a column is added to the table, so the
         * order is pinned here and every row is read by name.
         */
        private const val DONOR_COLUMNS =
            "id, name, age, gender, blood_group, phone, city, weight, " +
            "last_donation_date, auth_id, available_to_donate"
        private const val REQUEST_COLUMNS =
            "id, patient_name, hospital, blood_group, units_needed, urgency, " +
            "contact, status, created_at, requester_id, city, fulfilled_by, needed_by"
    }

    /**
     * FK enforcement is off by default in SQLite and has to be switched on per
     * connection.
     *
     * It is enabled here only when the schema is already at the current
     * version. onConfigure runs *before* onUpgrade, and the v3 -> v4 step
     * rebuilds the donations table; with enforcement already on, that copy
     * would abort on pre-existing orphan rows (donations left behind by
     * v1.2-v1.4, which never cleaned them up when a donor was deleted) and the
     * app would crash on launch. [onOpen] turns enforcement on for every other
     * case, including a fresh install, once the schema work has finished.
     */
    override fun onConfigure(db: SQLiteDatabase) {
        if (db.version >= DB_VERSION) db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        // Runs after onCreate/onUpgrade and outside their transaction, so this
        // also covers a brand-new database (db.version is 0 during onConfigure).
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE donors(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL, age INTEGER NOT NULL, gender TEXT NOT NULL,
                blood_group TEXT NOT NULL, phone TEXT NOT NULL, city TEXT NOT NULL,
                weight REAL NOT NULL, last_donation_date TEXT,
                auth_id TEXT, available_to_donate INTEGER NOT NULL DEFAULT 0)"""
        )
        db.execSQL(
            """CREATE TABLE donations(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                donor_id INTEGER NOT NULL, date TEXT NOT NULL, units INTEGER NOT NULL,
                FOREIGN KEY(donor_id) REFERENCES donors(id) ON DELETE CASCADE)"""
        )
        db.execSQL(
            """CREATE TABLE requests(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                patient_name TEXT NOT NULL, hospital TEXT NOT NULL,
                blood_group TEXT NOT NULL, units_needed INTEGER NOT NULL,
                urgency TEXT NOT NULL, contact TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'Pending', created_at TEXT NOT NULL,
                requester_id TEXT, city TEXT, fulfilled_by TEXT, needed_by TEXT)"""
        )
        db.execSQL(
            """CREATE TABLE stock(
                blood_group TEXT PRIMARY KEY, units INTEGER NOT NULL DEFAULT 0)"""
        )
        createOffersTable(db)
        createContactDetailsTable(db)
        createReportsTable(db)
        createStatusHistoryTable(db)
        createPhase3Tables(db)
        createIndexes(db)
        for (g in BloodCompatibility.ALL_GROUPS) {
            db.execSQL("INSERT INTO stock(blood_group, units) VALUES('$g', 0)")
        }
        seed(db)
        createUsersTable(db)
    }

    /** P2P: a donor's offer to fulfil a request. One row per (donor, request). */
    private fun createOffersTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE offers(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                request_id INTEGER NOT NULL, donor_id INTEGER NOT NULL,
                donor_auth_id TEXT, donor_name TEXT, donor_group TEXT,
                donor_city TEXT, status TEXT NOT NULL DEFAULT 'Offered',
                donor_confirmed_at TEXT, requester_confirmed_at TEXT,
                created_at TEXT NOT NULL)"""
        )
    }

    /** P2P: a donor's private phone, keyed by Auth user id. */
    private fun createContactDetailsTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE contact_details(
                user_id TEXT PRIMARY KEY, phone TEXT NOT NULL)"""
        )
    }

    /** P2P: a report filed against a request. */
    private fun createReportsTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE reports(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                request_id INTEGER NOT NULL, reporter_id TEXT, reason TEXT NOT NULL,
                created_at TEXT NOT NULL, resolved_at TEXT)"""
        )
    }

    /** Phase 2: one row per status transition, for the timeline screen. */
    private fun createStatusHistoryTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE request_status_history(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                request_id INTEGER NOT NULL,
                status TEXT NOT NULL,
                changed_at TEXT NOT NULL,
                actor TEXT)"""
        )
    }

    /** Phase 3: camps, attendance, appointment slots, donor verification and
     *  stock movements. Each is additive and independent of the others. */
    private fun createPhase3Tables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE camps(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL, location TEXT NOT NULL, city TEXT NOT NULL,
                camp_date TEXT NOT NULL, organizer TEXT NOT NULL DEFAULT '')"""
        )
        db.execSQL(
            """CREATE TABLE camp_attendance(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                camp_id INTEGER NOT NULL, donor_id INTEGER NOT NULL,
                attended_at TEXT NOT NULL,
                UNIQUE(camp_id, donor_id))"""
        )
        db.execSQL(
            """CREATE TABLE appointment_slots(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                slot_time TEXT NOT NULL, capacity INTEGER NOT NULL,
                booked INTEGER NOT NULL DEFAULT 0, note TEXT NOT NULL DEFAULT '')"""
        )
        db.execSQL(
            """CREATE TABLE appointment_bookings(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                slot_id INTEGER NOT NULL, donor_id INTEGER NOT NULL,
                created_at TEXT NOT NULL,
                UNIQUE(slot_id, donor_id))"""
        )
        db.execSQL(
            """CREATE TABLE donor_verifications(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                donor_id INTEGER NOT NULL, status TEXT NOT NULL,
                verified_by TEXT, verified_at TEXT, note TEXT NOT NULL DEFAULT '')"""
        )
        db.execSQL(
            """CREATE TABLE stock_movements(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                blood_group TEXT NOT NULL, delta INTEGER NOT NULL,
                reason TEXT NOT NULL, date TEXT NOT NULL)"""
        )
    }

    /** Accounts table, added in v2. Existing installs are migrated, not wiped. */
    private fun createUsersTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS users(
                username TEXT PRIMARY KEY, password_hash TEXT NOT NULL,
                role TEXT NOT NULL, donor_id INTEGER)"""
        )
    }

    private fun createIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_donations_donor_id ON donations(donor_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_offers_request_id ON offers(request_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_offers_donor_id ON offers(donor_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_status_history_request_id ON request_status_history(request_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_camp_attendance_camp_id ON camp_attendance(camp_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_appointment_bookings_slot_id ON appointment_bookings(slot_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_requests_requester_id ON requests(requester_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_requests_status ON requests(status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_donations_date ON donations(date)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Sequential, additive steps: an install that jumps several versions
        // (v1 -> v4) runs every step it missed, instead of only the first
        // branch that matches.
        //
        // There is deliberately NO else branch here. onUpgrade must never drop
        // user data — the previous version had an else branch that dropped
        // every table, which would have wiped all donors, donations, requests,
        // stock and accounts the first time DB_VERSION was bumped.
        if (oldVersion < 2) {
            // v1 -> v2: only add the accounts table, keep all existing
            // donors/stock/requests. The rows themselves are seeded by the
            // step below.
            createUsersTable(db)
        }
        if (oldVersion < 4) {
            // v3 -> v4: give donations.donor_id ON DELETE CASCADE so deleting a
            // donor also removes their donation history instead of leaving
            // orphan rows behind (see deleteDonor). Additive: every existing
            // donation row is copied across.
            rebuildDonationsWithCascade(db)
        }
        // v4 -> v5 rewrote the demo hashes in the PBKDF2 format. Those demo
        // accounts no longer exist (v8), so there is nothing to rewrite.
        if (oldVersion < 6) {
            // v6: P2P schema. Everything here is additive and non-destructive.
            // Existing manager requests keep a null requester_id (treated as
            // manager-owned); existing donors get available_to_donate = 0 and a
            // null auth_id (the seeded demo donors are manager data, not peer
            // accounts, so their phones are deliberately NOT copied into
            // contact_details — that only happens for donors with an auth_id).
            db.execSQL("ALTER TABLE requests ADD COLUMN requester_id TEXT")
            db.execSQL("ALTER TABLE requests ADD COLUMN city TEXT")
            db.execSQL("ALTER TABLE requests ADD COLUMN fulfilled_by TEXT")
            db.execSQL("ALTER TABLE requests ADD COLUMN needed_by TEXT")
            db.execSQL(
                "ALTER TABLE donors ADD COLUMN auth_id TEXT"
            )
            db.execSQL(
                "ALTER TABLE donors ADD COLUMN available_to_donate INTEGER NOT NULL DEFAULT 0"
            )
            createOffersTable(db)
            createContactDetailsTable(db)
            createReportsTable(db)
        }
        if (oldVersion < 8) {
            // v8: the local-only demo manager is gone. Its row is deleted so a
            // username without an email cannot be signed in at all — the role
            // now comes from the JWT, and this row could only mislead.
            db.delete("users", "username = ?", arrayOf("manager"))
        }
        if (oldVersion < 9) {
            // v9 (Phase 2): additive only. Existing requests keep their
            // current status; the timeline simply starts from the next change.
            createStatusHistoryTable(db)
        }
        if (oldVersion < 10) {
            // v10 (Phase 3): additive only. Six new tables, no existing row
            // touched. A jump from v8 -> v10 still runs v9 then this.
            createPhase3Tables(db)
        }
        if (oldVersion < 11) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_donations_donor_id ON donations(donor_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_offers_request_id ON offers(request_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_offers_donor_id ON offers(donor_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_status_history_request_id ON request_status_history(request_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_camp_attendance_camp_id ON camp_attendance(camp_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_appointment_bookings_slot_id ON appointment_bookings(slot_id)")
        }
        if (oldVersion < 12) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_requests_requester_id ON requests(requester_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_requests_status ON requests(status)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_donations_date ON donations(date)")
        }
    }

    /**
     * Recreates the donations table with `ON DELETE CASCADE`. SQLite has no
     * `ALTER TABLE ... ALTER CONSTRAINT`, so the standard rebuild applies:
     * create the new shape, copy every row, drop the old table, rename.
     *
     * This runs inside SQLiteOpenHelper's upgrade transaction and, by design,
     * before FK enforcement is switched on (see [onConfigure]), so rows whose
     * donor was already deleted by an older version are copied as-is rather
     * than aborting the upgrade.
     */
    private fun rebuildDonationsWithCascade(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE donations_v4(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                donor_id INTEGER NOT NULL, date TEXT NOT NULL, units INTEGER NOT NULL,
                FOREIGN KEY(donor_id) REFERENCES donors(id) ON DELETE CASCADE)"""
        )
        // Preserve the AUTOINCREMENT high-water mark so ids are never reused,
        // even for ids that were deleted before this upgrade.
        val previousSeq = db.rawQuery(
            "SELECT seq FROM sqlite_sequence WHERE name = 'donations'", null
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        db.execSQL(
            """INSERT INTO donations_v4(id, donor_id, date, units)
               SELECT id, donor_id, date, units FROM donations"""
        )
        db.execSQL("DROP TABLE donations")
        db.execSQL("ALTER TABLE donations_v4 RENAME TO donations")
        // Put the AUTOINCREMENT high-water mark back where it was, so an id that
        // was deleted before this upgrade is never handed out a second time.
        val currentSeq = db.rawQuery(
            "SELECT seq FROM sqlite_sequence WHERE name = 'donations'", null
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        val restoredSeq = maxOf(previousSeq, currentSeq)
        db.execSQL("DELETE FROM sqlite_sequence WHERE name = 'donations'")
        db.execSQL(
            "INSERT INTO sqlite_sequence(name, seq) VALUES('donations', ?)",
            arrayOf(restoredSeq)
        )
    }

    // ------------------------------------------------------------- accounts
    /**
     * Empties every local table, for "Delete my account".
     *
     * The tables are emptied, not dropped: the schema stays, so an app that
     * somehow survives this call still opens instead of crashing on a missing
     * table. `users` goes too — that is what forces the next start to show the
     * login screen rather than a cached, now-deleted account.
     *
     * Deliberately NOT in a transaction with anything server-side: the server
     * has already deleted the account by the time this runs, so keeping the
     * local copy would only leave the phone showing data that no longer exists.
     */
    fun wipeLocalData() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (table in listOf(
                "donations", "contact_details", "reports", "offers",
                "request_status_history", "requests", "donors", "stock", "users",
                "camps", "camp_attendance", "appointment_slots",
                "appointment_bookings", "donor_verifications", "stock_movements"
            )) {
                db.delete(table, null, null)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Inserts an account row. Returns the row id, or -1 when the username
     * already exists — `insert` does not throw on a primary-key conflict, it
     * just reports failure, so callers have to look at the result.
     */
    fun addUser(a: UserAccount): Long {
        val v = ContentValues().apply {
            put("username", a.username); put("password_hash", a.passwordHash)
            put("role", a.role); put("donor_id", a.donorId)
        }
        return writableDatabase.insert("users", null, v)
    }

    fun getUser(username: String): UserAccount? {
        return readableDatabase.rawQuery(
            "SELECT username, password_hash, role, donor_id FROM users WHERE username = ?",
            arrayOf(username)
        ).use { c ->
            if (!c.moveToFirst()) null else UserAccount(
                username = c.getString(0), passwordHash = c.getString(1),
                role = c.getString(2),
                donorId = if (c.isNull(3)) null else c.getLong(3)
            )
        }
    }

    /**
     * Rewrites a stored password hash in place. Used to migrate a hash that is
     * still in the old SHA-256 format once the password is known again — which
     * only happens at an online Supabase Auth sign-in.
     */
    fun updatePasswordHash(username: String, passwordHash: String) {
        val v = ContentValues().apply { put("password_hash", passwordHash) }
        writableDatabase.update("users", v, "username=?", arrayOf(username))
    }

    /**
     * Registers a donor AND their login account together (used by RegisterActivity).
     *
     * Returns the donor id, or -1 when the username already exists. Both rows go
     * in one transaction, so a duplicate username rolls the donor insert back
     * instead of leaving an orphan donor behind with no account.
     */
    fun registerDonorAccount(donor: Donor, username: String, passwordHash: String): Long {
        val db = writableDatabase
        var donorId = -1L
        db.beginTransaction()
        try {
            val newDonorId = addDonor(donor)
            val userRow = addUser(
                UserAccount(username, passwordHash, Session.ROLE_DONOR, newDonorId)
            )
            if (userRow > 0) {
                db.setTransactionSuccessful()
                donorId = newDonorId
            }
            // else: duplicate username. Not marking the transaction successful
            // makes endTransaction() undo the donor insert as well.
        } finally {
            db.endTransaction()
        }
        return donorId
    }

    // ------------------------------------------- Supabase merge helpers (v1.3)
    // These exist so the online copy and the local copy can share ids.
    // A row downloaded from Supabase keeps its server id here (SQLite
    // allows an explicit id in an INTEGER PRIMARY KEY column), so the
    // local users table (donor_id) and donation rows keep pointing at
    // the same donor. Upserts merge: a downloaded row replaces the local
    // row with the same id, and local-only rows are left untouched.
    // The users table is the local mirror of accounts: v1.4 signs
    // users in through Supabase Auth, and the local row (keyed by
    // email) maps the Auth user to a role and a donor profile, and
    // backs the offline-fallback login. The table itself is never
    // pushed to Supabase — Auth owns the server-side account.
    fun insertDonorWithId(d: Donor): Long {
        if (d.id <= 0) return addDonor(d)
        val db = writableDatabase
        val v = ContentValues().apply {
            put("name", d.name); put("age", d.age); put("gender", d.gender)
            put("blood_group", d.bloodGroup); put("phone", d.phone); put("city", d.city)
            put("weight", d.weightKg); put("last_donation_date", d.lastDonationDate)
            put("auth_id", d.authId)
            put("available_to_donate", if (d.availableToDonate) 1 else 0)
        }
        // Explicit upsert: update first, insert only when the row is new.
        // CONFLICT_REPLACE deletes and re-inserts the row, which with foreign
        // keys enforced would cascade-delete that donor's donation history as
        // a side effect of an ordinary pull.
        if (db.update("donors", v, "id=?", arrayOf(d.id.toString())) == 0) {
            v.put("id", d.id)
            db.insert("donors", null, v)
        }
        return d.id
    }

    fun upsertDonor(d: Donor) {
        if (d.id <= 0) return
        insertDonorWithId(d)
    }

    fun upsertDonation(d: Donation) {
        if (d.id <= 0) return
        val db = writableDatabase
        val v = ContentValues().apply {
            put("donor_id", d.donorId); put("date", d.date); put("units", d.units)
        }
        if (db.update("donations", v, "id=?", arrayOf(d.id.toString())) == 0) {
            v.put("id", d.id)
            db.insert("donations", null, v)
        }
    }

    fun insertRequestWithId(r: BloodRequest): Long {
        if (r.id <= 0) return addRequest(r)
        val db = writableDatabase
        val v = ContentValues().apply {
            put("patient_name", r.patientName); put("hospital", r.hospital)
            put("blood_group", r.bloodGroup); put("units_needed", r.unitsNeeded)
            put("urgency", r.urgency); put("contact", r.contact)
            put("status", r.status); put("created_at", r.createdAt)
            put("requester_id", r.requesterId)
            put("city", r.city)
            put("fulfilled_by", r.fulfilledBy)
            put("needed_by", r.neededBy)
        }
        val previous = getRequest(r.id)?.status
        if (db.update("requests", v, "id=?", arrayOf(r.id.toString())) == 0) {
            v.put("id", r.id)
            db.insert("requests", null, v)
        }
        // A pull can bring a status that changed on another phone. Record it
        // once (recordStatusChange dedups repeats) so the offline timeline
        // still shows the transition.
        if (StatusTimeline.isChange(previous, r.status)) {
            recordStatusChange(r.id, r.status, "server", LocalDate.now().toString())
        }
        return r.id
    }

    fun upsertRequest(r: BloodRequest) {
        if (r.id <= 0) return
        insertRequestWithId(r)
    }

    /**
     * P2P: counts open requests (anything not in a terminal state) owned by a
     * given requester. Used to enforce the hard 3-open-requests cap before an
     * insert; the server backs this up with a BEFORE INSERT trigger (RLS alone
     * cannot count cheaply).
     */
    fun openRequestCountForRequester(requesterId: String): Int {
        val terminal = listOf("Fulfilled", "Cancelled", "Expired")
        val placeholders = terminal.joinToString(",") { "?" }
        return readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM requests " +
                "WHERE requester_id = ? AND status NOT IN ($placeholders)",
            arrayOf(requesterId, *terminal.toTypedArray())
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    fun setStock(bloodGroup: String, units: Int) {
        val v = ContentValues().apply { put("units", units) }
        writableDatabase.update("stock", v, "blood_group=?", arrayOf(bloodGroup))
    }

    /**
     * Same as registerDonorAccount, but keeps a server-assigned donor id.
     *
     * Returns the donor id, or -1 when the account row could not be written
     * (the email already exists locally). One transaction, so a failure rolls
     * the donor insert back instead of leaving an orphan donor behind.
     */
    fun registerDonorAccountWithId(donor: Donor, username: String, passwordHash: String): Long {
        val db = writableDatabase
        var donorId = -1L
        db.beginTransaction()
        try {
            val newDonorId = insertDonorWithId(donor)
            val userRow = addUser(
                UserAccount(username, passwordHash, Session.ROLE_DONOR, newDonorId)
            )
            if (userRow > 0) {
                db.setTransactionSuccessful()
                donorId = newDonorId
            }
        } finally {
            db.endTransaction()
        }
        return donorId
    }

    /**
     * Re-links a donor profile that was created locally first (its
     * profile insert failed at registration) to the id Supabase
     * assigned when the profile finally synced: the local row is
     * replaced by the server row, and the account row plus any
     * donations recorded meanwhile are moved to the new id. If the
     * server id happens to equal the local id, the row is just
     * replaced in place and nothing is deleted.
     */
    fun relinkDonorProfile(oldId: Long, newDonor: Donor): Long {
        if (newDonor.id == oldId) {
            insertDonorWithId(newDonor)
            return oldId
        }
        insertDonorWithId(newDonor)
        val db = writableDatabase
        val v = ContentValues().apply { put("donor_id", newDonor.id) }
        db.update("users", v, "donor_id=?", arrayOf(oldId.toString()))
        db.update("donations", v, "donor_id=?", arrayOf(oldId.toString()))
        db.delete("donors", "id=?", arrayOf(oldId.toString()))
        return newDonor.id
    }

    /** A few sample donors so the app is demonstrable on first launch. */
    private fun seed(db: SQLiteDatabase) {
        val samples = listOf(
            Donor(name = "Ali Raza", age = 24, gender = "Male", bloodGroup = "B+", phone = "0300-1112233", city = "Faisalabad", weightKg = 68.0, lastDonationDate = null),
            Donor(name = "Fatima Noor", age = 21, gender = "Female", bloodGroup = "O+", phone = "0321-4455667", city = "Shahkot", weightKg = 55.0, lastDonationDate = null),
            Donor(name = "Usman Ali", age = 29, gender = "Male", bloodGroup = "O-", phone = "0333-9988776", city = "Jaranwala", weightKg = 74.0, lastDonationDate = null),
            Donor(name = "Ayesha Khan", age = 26, gender = "Female", bloodGroup = "A+", phone = "0345-2233445", city = "Faisalabad", weightKg = 60.0, lastDonationDate = null),
            Donor(name = "Bilal Ahmed", age = 32, gender = "Male", bloodGroup = "AB+", phone = "0301-6677889", city = "Lahore", weightKg = 80.0, lastDonationDate = null)
        )
        for (d in samples) insertDonor(db, d)
    }

    // ------------------------------------------------------------- donors
    private fun insertDonor(db: SQLiteDatabase, d: Donor): Long {
        val v = ContentValues().apply {
            put("name", d.name); put("age", d.age); put("gender", d.gender)
            put("blood_group", d.bloodGroup); put("phone", d.phone); put("city", d.city)
            put("weight", d.weightKg); put("last_donation_date", d.lastDonationDate)
            put("auth_id", d.authId)
            put("available_to_donate", if (d.availableToDonate) 1 else 0)
        }
        return db.insert("donors", null, v)
    }

    fun addDonor(d: Donor): Long = insertDonor(writableDatabase, d)

    fun getAllDonors(): List<Donor> {
        val out = mutableListOf<Donor>()
        readableDatabase.rawQuery(
            "SELECT $DONOR_COLUMNS FROM donors ORDER BY name", null
        ).use { c ->
            while (c.moveToNext()) out.add(readDonor(c))
        }
        return out
    }

    /** One row by id — a WHERE query, not a full scan of every donor. */
    fun getDonor(id: Long): Donor? {
        readableDatabase.rawQuery(
            "SELECT $DONOR_COLUMNS FROM donors WHERE id = ?", arrayOf(id.toString())
        ).use { c ->
            return if (c.moveToFirst()) readDonor(c) else null
        }
    }

    fun getDonorsByIds(ids: List<Long>): Map<Long, Donor> {
        if (ids.isEmpty()) return emptyMap()
        val placeholders = ids.joinToString(",") { "?" }
        val args = ids.map { it.toString() }.toTypedArray()
        val out = mutableMapOf<Long, Donor>()
        readableDatabase.rawQuery(
            "SELECT $DONOR_COLUMNS FROM donors WHERE id IN ($placeholders)", args
        ).use { c ->
            while (c.moveToNext()) {
                val d = readDonor(c)
                out[d.id] = d
            }
        }
        return out
    }

    fun getDonorsByBloodGroups(groups: List<String>): List<Donor> {
        if (groups.isEmpty()) return emptyList()
        val placeholders = groups.joinToString(",") { "?" }
        val out = mutableListOf<Donor>()
        readableDatabase.rawQuery(
            "SELECT $DONOR_COLUMNS FROM donors WHERE blood_group IN ($placeholders) ORDER BY name",
            groups.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) out.add(readDonor(c))
        }
        return out
    }

    fun donorCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM donors", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    fun eligibleDonorCount(today: LocalDate = LocalDate.now()): Int {
        val cutoff = today.minusDays(BloodCompatibility.MIN_GAP_DAYS).toString()
        return readableDatabase.rawQuery(
            """SELECT COUNT(*) FROM donors
               WHERE age >= ? AND age <= ? AND weight >= ?
               AND (last_donation_date IS NULL OR last_donation_date <= ?)""",
            arrayOf(
                BloodCompatibility.MIN_AGE.toString(),
                BloodCompatibility.MAX_AGE.toString(),
                BloodCompatibility.MIN_WEIGHT_KG.toString(),
                cutoff
            )
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    /** Removes a donor; their donations go with them (ON DELETE CASCADE, DB v4). */
    fun deleteDonor(id: Long) {
        writableDatabase.delete("donors", "id=?", arrayOf(id.toString()))
    }

    // ------------------------------------------------------------- donations & stock
    /** Records a donation: adds to history, updates the donor, and adds units to stock. */
    fun recordDonation(donor: Donor, units: Int, date: LocalDate = LocalDate.now()) {
        recordDonationInternal(donor, units, date, donationId = null)
    }

    /**
     * Same as [recordDonation], but stores the row under the id Supabase already
     * assigned, so the local history entry and the online row are the same row.
     * Without this, an online donation would be inserted here under a fresh
     * local id and then downloaded again under its server id — two entries for
     * one donation. [movementId] does the same for the Phase 3 movement row;
     * null keeps the local-only behaviour.
     */
    fun recordDonationWithId(
        donor: Donor,
        units: Int,
        donationId: Long,
        movementId: Long? = null,
        date: LocalDate = LocalDate.now()
    ) {
        recordDonationInternal(donor, units, date, donationId, movementId)
    }

    /**
     * The donation row, the donor's last-donation date and the stock increment
     * all land in one transaction, so a failure part-way cannot leave the stock
     * count disagreeing with the history.
     */
    private fun recordDonationInternal(
        donor: Donor,
        units: Int,
        date: LocalDate,
        donationId: Long?,
        movementId: Long? = null
    ) {
        val db = writableDatabase
        val dateStr = date.toString()
        db.beginTransaction()
        try {
            val v = ContentValues().apply {
                put("donor_id", donor.id); put("date", dateStr); put("units", units)
            }
            if (donationId != null) {
                // Explicit upsert, same reason as insertDonorWithId.
                if (db.update("donations", v, "id=?", arrayOf(donationId.toString())) == 0) {
                    v.put("id", donationId)
                    db.insert("donations", null, v)
                }
            } else {
                db.insert("donations", null, v)
            }
            val upd = ContentValues().apply { put("last_donation_date", dateStr) }
            db.update("donors", upd, "id=?", arrayOf(donor.id.toString()))
            db.execSQL(
                "UPDATE stock SET units = units + ? WHERE blood_group = ?",
                arrayOf(units, donor.bloodGroup)
            )
            // Phase 3: a dated inflow movement, so forecasting can use real burn.
            val mv = ContentValues().apply {
                put("blood_group", donor.bloodGroup); put("delta", units)
                put("reason", "donation"); put("date", dateStr)
            }
            if (movementId != null) {
                // Same upsert as the donation row: the server already owns
                // this movement, so the local copy takes its id and a later
                // pull updates it instead of adding a second one.
                if (db.update("stock_movements", mv, "id=?", arrayOf(movementId.toString())) == 0) {
                    mv.put("id", movementId)
                    db.insert("stock_movements", null, mv)
                }
            } else {
                db.insert("stock_movements", null, mv)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * P2P: records a peer donation — the history row and the donor's
     * last-donation date, and deliberately NOT the stock increment that
     * [recordDonation] does.
     *
     * A peer donation is a private arrangement between two people; the blood
     * never enters the blood bank's inventory, so adding units to stock would
     * overstate what the manager can actually issue (see DESIGN_P2P.md §6).
     */
    fun recordPeerDonation(donorId: Long, date: LocalDate) {
        val db = writableDatabase
        val dateStr = date.toString()
        db.beginTransaction()
        try {
            val v = ContentValues().apply {
                put("donor_id", donorId); put("date", dateStr); put("units", 1)
            }
            db.insert("donations", null, v)
            val upd = ContentValues().apply { put("last_donation_date", dateStr) }
            db.update("donors", upd, "id=?", arrayOf(donorId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun donationsForDonor(donorId: Long): List<Donation> {
        val out = mutableListOf<Donation>()
        val sql = """SELECT d.id, d.donor_id, dn.name, dn.blood_group, d.date, d.units
                     FROM donations d JOIN donors dn ON dn.id = d.donor_id
                     WHERE d.donor_id = ? ORDER BY d.date DESC"""
        readableDatabase.rawQuery(sql, arrayOf(donorId.toString())).use { c ->
            while (c.moveToNext()) {
                out.add(Donation(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5)))
            }
        }
        return out
    }

    fun stockLevels(): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
        readableDatabase.rawQuery("SELECT blood_group, units FROM stock", null).use { c ->
            while (c.moveToNext()) out[c.getString(0)] = c.getInt(1)
        }
        return BloodCompatibility.ALL_GROUPS.associateWith { out[it] ?: 0 }
    }

    fun totalUnitsInStock(): Int =
        readableDatabase.rawQuery("SELECT COALESCE(SUM(units),0) FROM stock", null)
            .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun donationsThisMonth(): Int {
        val today = LocalDate.now()
        val from = today.withDayOfMonth(1).toString()
        val until = today.withDayOfMonth(1).plusMonths(1).toString()
        return readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(units),0) FROM donations WHERE date >= ? AND date < ?",
            arrayOf(from, until)
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    // ------------------------------------------------------------- requests
    fun addRequest(r: BloodRequest): Long {
        val v = ContentValues().apply {
            put("patient_name", r.patientName); put("hospital", r.hospital)
            put("blood_group", r.bloodGroup); put("units_needed", r.unitsNeeded)
            put("urgency", r.urgency); put("contact", r.contact)
            put("status", r.status); put("created_at", r.createdAt)
            put("requester_id", r.requesterId)
            put("city", r.city)
            put("fulfilled_by", r.fulfilledBy)
            put("needed_by", r.neededBy)
        }
        return writableDatabase.insert("requests", null, v)
    }

    fun getAllRequests(): List<BloodRequest> {
        val out = mutableListOf<BloodRequest>()
        readableDatabase.rawQuery(
            "SELECT $REQUEST_COLUMNS FROM requests ORDER BY id DESC", null
        ).use { c ->
            while (c.moveToNext()) out.add(readRequest(c))
        }
        return out
    }

    fun getRequestsByIds(ids: List<Long>): Map<Long, BloodRequest> {
        if (ids.isEmpty()) return emptyMap()
        val out = mutableMapOf<Long, BloodRequest>()
        val batchSize = 500
        for (chunk in ids.chunked(batchSize)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            readableDatabase.rawQuery(
                "SELECT $REQUEST_COLUMNS FROM requests WHERE id IN ($placeholders)", args
            ).use { c ->
                while (c.moveToNext()) {
                    val r = readRequest(c)
                    out[r.id] = r
                }
            }
        }
        return out
    }

    fun getRequestsForRequester(requesterId: String): List<BloodRequest> {
        val out = mutableListOf<BloodRequest>()
        readableDatabase.rawQuery(
            "SELECT $REQUEST_COLUMNS FROM requests WHERE requester_id = ? ORDER BY id DESC",
            arrayOf(requesterId)
        ).use { c ->
            while (c.moveToNext()) out.add(readRequest(c))
        }
        return out
    }

    fun getOpenPeerRequests(excludeRequesterId: String?): List<BloodRequest> {
        val out = mutableListOf<BloodRequest>()
        val sql = buildString {
            append("SELECT $REQUEST_COLUMNS FROM requests ")
            append("WHERE requester_id IS NOT NULL AND requester_id != '' ")
            append("AND status NOT IN ('Fulfilled','Cancelled','Expired') ")
            if (excludeRequesterId != null) append("AND requester_id != ? ")
            append("ORDER BY id DESC")
        }
        val args = if (excludeRequesterId != null) arrayOf(excludeRequesterId) else null
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) out.add(readRequest(c))
        }
        return out
    }

    /** One row by id — a WHERE query, not a full scan of every request. */
    fun getRequest(id: Long): BloodRequest? {
        readableDatabase.rawQuery(
            "SELECT $REQUEST_COLUMNS FROM requests WHERE id = ?", arrayOf(id.toString())
        ).use { c ->
            return if (c.moveToFirst()) readRequest(c) else null
        }
    }

    /** Counted in SQL; loading every request just to filter them was wasteful. */
    fun pendingRequestCount(): Int = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM requests WHERE status = ?", arrayOf("Pending")
    ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /** P2P: sets a request's status locally (Matched / Fulfilled / Cancelled / Expired). */
    fun setRequestStatus(id: Long, status: String) {
        setRequestStatus(id, status, if (Session.isManager) "manager" else "requester")
    }

    /**
     * Phase 2: the same status write, but with an explicit actor for the
     * timeline. [actor] is a CODE ("requester" / "manager" / "server" /
     * "donor"), never a name or Auth id — the UI translates it, so an Urdu
     * screen does not show English words from the database.
     */
    fun setRequestStatus(id: Long, status: String, actor: String) {
        val v = ContentValues().apply { put("status", status) }
        writableDatabase.update("requests", v, "id=?", arrayOf(id.toString()))
        recordStatusChange(id, status, actor, LocalDate.now().toString())
    }

    // ----------------------------------------------- Phase 2: status history

    /**
     * Appends a timeline row only when the status really changed. A Supabase
     * pull repeats the same status on every refresh; without this guard the
     * timeline would grow a new row each time the screen is opened.
     */
    fun recordStatusChange(requestId: Long, status: String, actor: String?, at: String) {
        val previous = lastStatus(requestId)
        if (StatusTimeline.isChange(previous, status).not()) return
        val v = ContentValues().apply {
            put("request_id", requestId); put("status", status)
            put("changed_at", at); put("actor", actor)
        }
        writableDatabase.insert("request_status_history", null, v)
    }

    private fun lastStatus(requestId: Long): String? =
        readableDatabase.rawQuery(
            "SELECT status FROM request_status_history WHERE request_id = ? " +
                "ORDER BY id DESC LIMIT 1",
            arrayOf(requestId.toString())
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }

    fun statusEvents(requestId: Long): List<StatusEvent> {
        val out = mutableListOf<StatusEvent>()
        readableDatabase.rawQuery(
            "SELECT id, request_id, status, changed_at, actor " +
                "FROM request_status_history WHERE request_id = ? ORDER BY changed_at ASC, id ASC",
            arrayOf(requestId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    StatusEvent(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4))
                )
            }
        }
        return out
    }

    /** Merges a downloaded history row by id (update first; insert when new). */
    fun upsertStatusEvent(e: StatusEvent) {
        if (e.id <= 0) return
        val v = ContentValues().apply {
            put("request_id", e.requestId); put("status", e.status)
            put("changed_at", e.changedAt); put("actor", e.actor)
        }
        val db = writableDatabase
        if (db.update("request_status_history", v, "id=?", arrayOf(e.id.toString())) == 0) {
            v.put("id", e.id)
            db.insert("request_status_history", null, v)
        }
    }

    /** P2P: records how a request was fulfilled ("stock" or "donor"). */
    fun setRequestFulfilledBy(id: Long, fulfilledBy: String) {
        val v = ContentValues().apply { put("fulfilled_by", fulfilledBy) }
        writableDatabase.update("requests", v, "id=?", arrayOf(id.toString()))
    }

    // ------------------------------------------------------------- P2P: offers

    /** Inserts an offer; returns the row id. One offer row per (donor, request). */
    fun insertOffer(o: Offer): Long {
        val v = ContentValues().apply {
            put("request_id", o.requestId); put("donor_id", o.donorId)
            put("donor_auth_id", o.donorAuthId)
            put("donor_name", o.donorName); put("donor_group", o.donorGroup)
            put("donor_city", o.donorCity); put("status", o.status)
            put("donor_confirmed_at", o.donorConfirmedAt)
            put("requester_confirmed_at", o.requesterConfirmedAt)
            put("created_at", o.createdAt)
        }
        return writableDatabase.insert("offers", null, v)
    }

    fun getOffer(id: Long): Offer? {
        readableDatabase.rawQuery(
            "SELECT * FROM offers WHERE id = ?", arrayOf(id.toString())
        ).use { c -> return if (c.moveToFirst()) readOffer(c) else null }
    }

    /** The single offer a given donor has made on a given request (or null). */
    fun getOffer(requestId: Long, donorId: Long): Offer? {
        readableDatabase.rawQuery(
            "SELECT * FROM offers WHERE request_id = ? AND donor_id = ?",
            arrayOf(requestId.toString(), donorId.toString())
        ).use { c -> return if (c.moveToFirst()) readOffer(c) else null }
    }

    fun getOffersForRequest(requestId: Long): List<Offer> {
        val out = mutableListOf<Offer>()
        readableDatabase.rawQuery(
            "SELECT * FROM offers WHERE request_id = ? ORDER BY id ASC",
            arrayOf(requestId.toString())
        ).use { c -> while (c.moveToNext()) out.add(readOffer(c)) }
        return out
    }

    /** Every offer, newest first. Used by the manager moderation screen. */
    fun getAllOffers(): List<Offer> {
        val out = mutableListOf<Offer>()
        readableDatabase.rawQuery(
            "SELECT * FROM offers ORDER BY id DESC", null
        ).use { c -> while (c.moveToNext()) out.add(readOffer(c)) }
        return out
    }

    /** Merges a downloaded offer by id (update first; insert only when new). */
    fun upsertOffer(o: Offer) {
        if (o.id <= 0) return
        val v = ContentValues().apply {
            put("request_id", o.requestId); put("donor_id", o.donorId)
            put("donor_auth_id", o.donorAuthId)
            put("donor_name", o.donorName); put("donor_group", o.donorGroup)
            put("donor_city", o.donorCity); put("status", o.status)
            put("donor_confirmed_at", o.donorConfirmedAt)
            put("requester_confirmed_at", o.requesterConfirmedAt)
            put("created_at", o.createdAt)
        }
        if (writableDatabase.update("offers", v, "id=?", arrayOf(o.id.toString())) == 0) {
            v.put("id", o.id)
            writableDatabase.insert("offers", null, v)
        }
    }

    /** Updates an offer's status (Offered / Accepted / Declined / Completed). */
    fun setOfferStatus(id: Long, status: String) {
        val v = ContentValues().apply { put("status", status) }
        writableDatabase.update("offers", v, "id=?", arrayOf(id.toString()))
    }

    fun setOfferDonorConfirmed(id: Long, at: String) {
        val v = ContentValues().apply { put("donor_confirmed_at", at) }
        writableDatabase.update("offers", v, "id=?", arrayOf(id.toString()))
    }

    fun setOfferRequesterConfirmed(id: Long, at: String) {
        val v = ContentValues().apply { put("requester_confirmed_at", at) }
        writableDatabase.update("offers", v, "id=?", arrayOf(id.toString()))
    }

    // ------------------------------------------------------------- P2P: contact_details

    /** The private phone for a user id, or null when none is stored. */
    fun getContactDetails(userId: String): ContactDetail? {
        readableDatabase.rawQuery(
            "SELECT user_id, phone FROM contact_details WHERE user_id = ?",
            arrayOf(userId)
        ).use { c ->
            return if (c.moveToFirst()) ContactDetail(c.getString(0), c.getString(1)) else null
        }
    }

    /** Inserts or replaces a user's private phone (keyed by user id). */
    fun upsertContactDetails(c: ContactDetail) {
        val v = ContentValues().apply { put("user_id", c.userId); put("phone", c.phone) }
        writableDatabase.insertWithOnConflict(
            "contact_details", null, v, SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    // ------------------------------------------------------------- P2P: reports

    fun insertReport(r: Report): Long {
        val v = ContentValues().apply {
            put("request_id", r.requestId); put("reporter_id", r.reporterId)
            put("reason", r.reason); put("created_at", r.createdAt)
            put("resolved_at", r.resolvedAt)
        }
        return writableDatabase.insert("reports", null, v)
    }

    /** All reports, newest first. Manager-only in the UI; RLS enforces it too. */
    fun getReports(): List<Report> {
        val out = mutableListOf<Report>()
        readableDatabase.rawQuery(
            "SELECT * FROM reports ORDER BY id DESC", null
        ).use { c -> while (c.moveToNext()) out.add(readReport(c)) }
        return out
    }

    fun getReportsForRequest(requestId: Long): List<Report> {
        val out = mutableListOf<Report>()
        readableDatabase.rawQuery(
            "SELECT * FROM reports WHERE request_id = ? ORDER BY id DESC",
            arrayOf(requestId.toString())
        ).use { c -> while (c.moveToNext()) out.add(readReport(c)) }
        return out
    }

    fun markReportResolved(id: Long, at: String) {
        val v = ContentValues().apply { put("resolved_at", at) }
        writableDatabase.update("reports", v, "id=?", arrayOf(id.toString()))
    }

    /** Merges a downloaded report by id (update first; insert only when new). */
    fun upsertReport(r: Report) {
        if (r.id <= 0) return
        val v = ContentValues().apply {
            put("request_id", r.requestId); put("reporter_id", r.reporterId)
            put("reason", r.reason); put("created_at", r.createdAt)
            put("resolved_at", r.resolvedAt)
        }
        if (writableDatabase.update("reports", v, "id=?", arrayOf(r.id.toString())) == 0) {
            v.put("id", r.id)
            writableDatabase.insert("reports", null, v)
        }
    }

    private fun readOffer(c: Cursor): Offer = Offer(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        requestId = c.getLong(c.getColumnIndexOrThrow("request_id")),
        donorId = c.getLong(c.getColumnIndexOrThrow("donor_id")),
        donorAuthId = c.getString(c.getColumnIndexOrThrow("donor_auth_id")),
        donorName = c.getString(c.getColumnIndexOrThrow("donor_name")) ?: "",
        donorGroup = c.getString(c.getColumnIndexOrThrow("donor_group")) ?: "",
        donorCity = c.getString(c.getColumnIndexOrThrow("donor_city")) ?: "",
        status = c.getString(c.getColumnIndexOrThrow("status")) ?: "Offered",
        donorConfirmedAt = c.getString(c.getColumnIndexOrThrow("donor_confirmed_at")),
        requesterConfirmedAt = c.getString(c.getColumnIndexOrThrow("requester_confirmed_at")),
        createdAt = c.getString(c.getColumnIndexOrThrow("created_at")) ?: ""
    )

    private fun readReport(c: Cursor): Report = Report(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        requestId = c.getLong(c.getColumnIndexOrThrow("request_id")),
        reporterId = c.getString(c.getColumnIndexOrThrow("reporter_id")),
        reason = c.getString(c.getColumnIndexOrThrow("reason")) ?: "",
        createdAt = c.getString(c.getColumnIndexOrThrow("created_at")) ?: "",
        resolvedAt = c.getString(c.getColumnIndexOrThrow("resolved_at"))
    )

    // ------------------------------------------------------------- row mapping

    private fun readDonor(c: Cursor): Donor = Donor(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        age = c.getInt(c.getColumnIndexOrThrow("age")),
        gender = c.getString(c.getColumnIndexOrThrow("gender")),
        bloodGroup = c.getString(c.getColumnIndexOrThrow("blood_group")),
        phone = c.getString(c.getColumnIndexOrThrow("phone")),
        city = c.getString(c.getColumnIndexOrThrow("city")),
        weightKg = c.getDouble(c.getColumnIndexOrThrow("weight")),
        lastDonationDate = c.getString(c.getColumnIndexOrThrow("last_donation_date")),
        authId = c.getString(c.getColumnIndexOrThrow("auth_id")),
        availableToDonate = c.getInt(c.getColumnIndexOrThrow("available_to_donate")) != 0
    )

    private fun readRequest(c: Cursor): BloodRequest = BloodRequest(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        patientName = c.getString(c.getColumnIndexOrThrow("patient_name")),
        hospital = c.getString(c.getColumnIndexOrThrow("hospital")),
        bloodGroup = c.getString(c.getColumnIndexOrThrow("blood_group")),
        unitsNeeded = c.getInt(c.getColumnIndexOrThrow("units_needed")),
        urgency = c.getString(c.getColumnIndexOrThrow("urgency")),
        contact = c.getString(c.getColumnIndexOrThrow("contact")),
        status = c.getString(c.getColumnIndexOrThrow("status")),
        createdAt = c.getString(c.getColumnIndexOrThrow("created_at")),
        requesterId = c.getString(c.getColumnIndexOrThrow("requester_id")),
        city = c.getString(c.getColumnIndexOrThrow("city")) ?: "",
        fulfilledBy = c.getString(c.getColumnIndexOrThrow("fulfilled_by")),
        neededBy = c.getString(c.getColumnIndexOrThrow("needed_by"))
    )

    /**
     * Fulfils a request from matching stock (exact group first). Returns false if stock is short.
     * The stock check, the stock decrement and the status change share one
     * transaction, so the request can never be marked Fulfilled without the
     * units actually leaving stock (or vice versa).
     */
    /**
     * Fulfils a request from local stock. [movementId] is the server id of
     * the stock-movement row the online fulfilment already wrote (Phase 3);
     * the local movement then takes that id, so a later pull updates it
     * instead of adding a second one. Null keeps the local-only behaviour
     * (offline, or the server could not be asked).
     */
    fun fulfillRequest(r: BloodRequest, movementId: Long? = null): Boolean {
        val db = writableDatabase
        var fulfilled = false
        db.beginTransaction()
        try {
            val available = stockLevels()[r.bloodGroup] ?: 0
            if (available >= r.unitsNeeded) {
                db.execSQL(
                    "UPDATE stock SET units = units - ? WHERE blood_group = ?",
                    arrayOf(r.unitsNeeded, r.bloodGroup)
                )
                // Phase 3: a dated outflow movement, paired with the stock debit
                // so the forecast's burn rate is real, not guessed.
                val mv = ContentValues().apply {
                    put("blood_group", r.bloodGroup); put("delta", -r.unitsNeeded)
                    put("reason", "fulfilment"); put("date", LocalDate.now().toString())
                }
                if (movementId != null) {
                    if (db.update("stock_movements", mv, "id=?", arrayOf(movementId.toString())) == 0) {
                        mv.put("id", movementId)
                        db.insert("stock_movements", null, mv)
                    }
                } else {
                    db.insert("stock_movements", null, mv)
                }
                val upd = ContentValues().apply { put("status", "Fulfilled") }
                db.update("requests", upd, "id=?", arrayOf(r.id.toString()))
                // Same transaction as the stock debit, so a fulfilled request
                // always has a matching timeline row (or neither).
                val history = ContentValues().apply {
                    put("request_id", r.id); put("status", "Fulfilled")
                    put("changed_at", LocalDate.now().toString()); put("actor", "manager")
                }
                db.insert("request_status_history", null, history)
                db.setTransactionSuccessful()
                fulfilled = true
            }
        } finally {
            db.endTransaction()
        }
        return fulfilled
    }

    // ----------------------------------------------------- Phase 3: camps
    fun insertCamp(c: Camp): Long {
        val v = ContentValues().apply {
            put("name", c.name); put("location", c.location); put("city", c.city)
            put("camp_date", c.campDate); put("organizer", c.organizer)
        }
        return writableDatabase.insert("camps", null, v)
    }

    fun getAllCamps(): List<Camp> {
        val out = mutableListOf<Camp>()
        readableDatabase.rawQuery(
            "SELECT id, name, location, city, camp_date, organizer FROM camps ORDER BY camp_date ASC", null
        ).use { c ->
            while (c.moveToNext()) out.add(
                Camp(
                    id = c.getLong(0), name = c.getString(1), location = c.getString(2),
                    city = c.getString(3), campDate = c.getString(4), organizer = c.getString(5)
                )
            )
        }
        return out
    }

    fun getCamp(id: Long): Camp? {
        readableDatabase.rawQuery(
            "SELECT id, name, location, city, camp_date, organizer FROM camps WHERE id = ?",
            arrayOf(id.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            return Camp(
                id = c.getLong(0), name = c.getString(1), location = c.getString(2),
                city = c.getString(3), campDate = c.getString(4), organizer = c.getString(5)
            )
        }
    }

    /** Records (or ignores) a donor's check-in at a camp. */
    fun recordAttendance(campId: Long, donorId: Long, attendedAt: String): Boolean {
        val v = ContentValues().apply {
            put("camp_id", campId); put("donor_id", donorId); put("attended_at", attendedAt)
        }
        return writableDatabase.insertWithOnConflict(
            "camp_attendance", null, v, SQLiteDatabase.CONFLICT_IGNORE
        ) != -1L
    }

    fun getAttendance(campId: Long): List<CampAttendance> {
        val out = mutableListOf<CampAttendance>()
        readableDatabase.rawQuery(
            "SELECT id, camp_id, donor_id, attended_at FROM camp_attendance WHERE camp_id = ? ORDER BY attended_at ASC",
            arrayOf(campId.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(
                CampAttendance(
                    id = c.getLong(0), campId = c.getLong(1), donorId = c.getLong(2),
                    attendedAt = c.getString(3)
                )
            )
        }
        return out
    }

    fun hasAttended(campId: Long, donorId: Long): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM camp_attendance WHERE camp_id = ? AND donor_id = ?",
            arrayOf(campId.toString(), donorId.toString())
        ).use { it.moveToFirst() }

    // -------------------------------------------- Phase 3: appointment slots
    fun insertSlot(s: AppointmentSlot): Long {
        val v = ContentValues().apply {
            put("slot_time", s.slotTime); put("capacity", s.capacity)
            put("booked", s.booked); put("note", s.note)
        }
        return writableDatabase.insert("appointment_slots", null, v)
    }

    fun getAllSlots(): List<AppointmentSlot> {
        val out = mutableListOf<AppointmentSlot>()
        readableDatabase.rawQuery(
            "SELECT id, slot_time, capacity, booked, note FROM appointment_slots ORDER BY slot_time ASC", null
        ).use { c ->
            while (c.moveToNext()) out.add(
                AppointmentSlot(
                    id = c.getLong(0), slotTime = c.getString(1), capacity = c.getInt(2),
                    booked = c.getInt(3), note = c.getString(4)
                )
            )
        }
        return out
    }

    fun getSlot(id: Long): AppointmentSlot? {
        readableDatabase.rawQuery(
            "SELECT id, slot_time, capacity, booked, note FROM appointment_slots WHERE id = ?",
            arrayOf(id.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            return AppointmentSlot(
                id = c.getLong(0), slotTime = c.getString(1), capacity = c.getInt(2),
                booked = c.getInt(3), note = c.getString(4)
            )
        }
    }

    /**
     * Books a slot inside ONE transaction: the slot read, the duplicate check,
     * the insert and the booked increment are atomic, so two calls racing the
     * same last seat (the background pool has several threads) cannot both
     * succeed, duplicate a booking or overcount booked.
     *
     * The returned [AppointmentRules.BookResult] is exactly what the UI
     * consults: Ok only after the booking row really landed (and only then is
     * booked incremented), Duplicate when this donor already holds a booking
     * (even if the slot is also full), Full when there is no capacity or the
     * slot is gone, and Failed when the insert returned no row id — in which
     * case the transaction is rolled back and booked is left untouched.
     */
    fun bookSlot(slotId: Long, donorId: Long, createdAt: String): AppointmentRules.BookResult {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val slot = getSlot(slotId) ?: return AppointmentRules.BookResult.Full
            val alreadyBooked = hasBooking(slotId, donorId)
            val decision = AppointmentRules.evaluate(slot.capacity, slot.booked, alreadyBooked)
            if (decision == AppointmentRules.BookResult.Ok) {
                val b = ContentValues().apply {
                    put("slot_id", slotId); put("donor_id", donorId); put("created_at", createdAt)
                }
                val inserted = AppointmentRules.resultForInsert(
                    db.insert("appointment_bookings", null, b)
                )
                if (inserted == AppointmentRules.BookResult.Ok) {
                    db.execSQL(
                        "UPDATE appointment_slots SET booked = booked + 1 WHERE id = ?",
                        arrayOf(slotId.toString())
                    )
                    db.setTransactionSuccessful()
                }
                inserted
            } else {
                decision
            }
        } finally {
            db.endTransaction()
        }
    }

    fun getBookings(slotId: Long): List<AppointmentBooking> {
        val out = mutableListOf<AppointmentBooking>()
        readableDatabase.rawQuery(
            "SELECT id, slot_id, donor_id, created_at FROM appointment_bookings WHERE slot_id = ? ORDER BY created_at ASC",
            arrayOf(slotId.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(
                AppointmentBooking(
                    id = c.getLong(0), slotId = c.getLong(1), donorId = c.getLong(2),
                    createdAt = c.getString(3)
                )
            )
        }
        return out
    }

    fun getBookedSlotIds(donorId: Long): Set<Long> {
        val out = mutableSetOf<Long>()
        readableDatabase.rawQuery(
            "SELECT slot_id FROM appointment_bookings WHERE donor_id = ?",
            arrayOf(donorId.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0))
        }
        return out
    }

    fun hasBooking(slotId: Long, donorId: Long): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM appointment_bookings WHERE slot_id = ? AND donor_id = ?",
            arrayOf(slotId.toString(), donorId.toString())
        ).use { it.moveToFirst() }

    // ----------------------------------------------- Phase 3: verification
    fun insertVerification(v: Verification): Long {
        val cv = ContentValues().apply {
            put("donor_id", v.donorId); put("status", v.status)
            put("verified_by", v.verifiedBy); put("verified_at", v.verifiedAt); put("note", v.note)
        }
        return writableDatabase.insert("donor_verifications", null, cv)
    }

    fun getVerifications(donorId: Long): List<Verification> {
        val out = mutableListOf<Verification>()
        readableDatabase.rawQuery(
            "SELECT id, donor_id, status, verified_by, verified_at, note FROM donor_verifications WHERE donor_id = ? ORDER BY id ASC",
            arrayOf(donorId.toString())
        ).use { c ->
            while (c.moveToNext()) out.add(
                Verification(
                    id = c.getLong(0), donorId = c.getLong(1), status = c.getString(2),
                    verifiedBy = c.getString(3), verifiedAt = c.getString(4), note = c.getString(5)
                )
            )
        }
        return out
    }

    /** True when the donor's latest verification record is "verified". */
    fun isDonorVerified(donorId: Long): Boolean {
        readableDatabase.rawQuery(
            "SELECT status FROM donor_verifications WHERE donor_id = ? ORDER BY id DESC LIMIT 1",
            arrayOf(donorId.toString())
        ).use { c ->
            return c.moveToFirst() && c.getString(0) == VerificationRules.VERIFIED
        }
    }

    // -------------------------------------------- Phase 3: stock movements
    fun insertMovement(m: Movement): Long {
        val v = ContentValues().apply {
            put("blood_group", m.bloodGroup); put("delta", m.delta)
            put("reason", m.reason); put("date", m.date)
        }
        return writableDatabase.insert("stock_movements", null, v)
    }

    fun getAllMovements(): List<Movement> {
        val out = mutableListOf<Movement>()
        readableDatabase.rawQuery(
            "SELECT id, blood_group, delta, reason, date FROM stock_movements ORDER BY date ASC, id ASC", null
        ).use { c ->
            while (c.moveToNext()) out.add(
                Movement(
                    id = c.getLong(0), bloodGroup = c.getString(1), delta = c.getInt(2),
                    reason = c.getString(3), date = c.getString(4)
                )
            )
        }
        return out
    }

    // -------------------------------------------- Phase 3: sync upserts
    //
    // Same shape as upsertDonor / upsertOffer: update by server id first,
    // insert with the server id only when the row is new, so a local-only
    // row (created offline, never uploaded) is never wiped by a pull.
    // The server `created_at` column has no local counterpart and is not
    // stored; local ordering uses camp_date / slot_time / date instead.

    /** Merges a downloaded camp by id. */
    fun upsertCamp(c: Camp) {
        if (c.id <= 0) return
        val v = ContentValues().apply {
            put("name", c.name); put("location", c.location); put("city", c.city)
            put("camp_date", c.campDate); put("organizer", c.organizer)
        }
        if (writableDatabase.update("camps", v, "id=?", arrayOf(c.id.toString())) == 0) {
            v.put("id", c.id)
            writableDatabase.insert("camps", null, v)
        }
    }

    /** Merges a downloaded check-in by id. */
    fun upsertCampAttendance(a: CampAttendance) {
        if (a.id <= 0) return
        val db = writableDatabase
        val v = ContentValues().apply {
            put("camp_id", a.campId); put("donor_id", a.donorId); put("attended_at", a.attendedAt)
        }
        if (db.update("camp_attendance", v, "id=?", arrayOf(a.id.toString())) == 0) {
            v.put("id", a.id)
            if (db.insert("camp_attendance", null, v) == -1L) {
                // A local-only row already holds this (camp, donor) pair
                // under a different id (checked in offline, never
                // uploaded). The server row wins: drop the local shadow
                // and store the server row in its place.
                db.delete(
                    "camp_attendance", "camp_id=? AND donor_id=? AND id!=?",
                    arrayOf(a.campId.toString(), a.donorId.toString(), a.id.toString())
                )
                db.insert("camp_attendance", null, v)
            }
        }
    }

    /** Merges a downloaded slot by id. The server `booked` count is
     *  authoritative and overwrites the local one. */
    fun upsertSlot(s: AppointmentSlot) {
        if (s.id <= 0) return
        val v = ContentValues().apply {
            put("slot_time", s.slotTime); put("capacity", s.capacity)
            put("booked", s.booked); put("note", s.note)
        }
        if (writableDatabase.update("appointment_slots", v, "id=?", arrayOf(s.id.toString())) == 0) {
            v.put("id", s.id)
            writableDatabase.insert("appointment_slots", null, v)
        }
    }

    /** Merges a downloaded booking by id. */
    fun upsertBooking(b: AppointmentBooking) {
        if (b.id <= 0) return
        val db = writableDatabase
        val v = ContentValues().apply {
            put("slot_id", b.slotId); put("donor_id", b.donorId); put("created_at", b.createdAt)
        }
        if (db.update("appointment_bookings", v, "id=?", arrayOf(b.id.toString())) == 0) {
            v.put("id", b.id)
            if (db.insert("appointment_bookings", null, v) == -1L) {
                // Same shadow-row case as upsertCampAttendance: a
                // local-only booking already holds this (slot, donor)
                // pair under a different id. The server row wins.
                db.delete(
                    "appointment_bookings", "slot_id=? AND donor_id=? AND id!=?",
                    arrayOf(b.slotId.toString(), b.donorId.toString(), b.id.toString())
                )
                db.insert("appointment_bookings", null, v)
            }
        }
    }

    /** Merges a downloaded verification by id. */
    fun upsertVerification(v: Verification) {
        if (v.id <= 0) return
        val cv = ContentValues().apply {
            put("donor_id", v.donorId); put("status", v.status)
            put("verified_by", v.verifiedBy); put("verified_at", v.verifiedAt); put("note", v.note)
        }
        if (writableDatabase.update("donor_verifications", cv, "id=?", arrayOf(v.id.toString())) == 0) {
            cv.put("id", v.id)
            writableDatabase.insert("donor_verifications", null, cv)
        }
    }

    /** Merges a downloaded stock movement by id. */
    fun upsertMovement(m: Movement) {
        if (m.id <= 0) return
        val v = ContentValues().apply {
            put("blood_group", m.bloodGroup); put("delta", m.delta)
            put("reason", m.reason); put("date", m.date)
        }
        if (writableDatabase.update("stock_movements", v, "id=?", arrayOf(m.id.toString())) == 0) {
            v.put("id", m.id)
            writableDatabase.insert("stock_movements", null, v)
        }
    }

    /**
     * Stores a booking that already exists online (server id known) and
     * keeps the local `booked` count in step. The server trigger already
     * incremented its own counter; this mirrors it locally so the slot
     * screen shows the right count before the next pull.
     *
     * The count is bumped only when this donor did not already hold a
     * local booking on the slot — a pulled server row replacing a
     * local-only shadow row must not count the same seat twice.
     */
    fun storeRemoteBooking(b: AppointmentBooking) {
        if (b.id <= 0) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val already = hasBooking(b.slotId, b.donorId)
            upsertBooking(b)
            if (!already) {
                db.execSQL(
                    "UPDATE appointment_slots SET booked = booked + 1 WHERE id = ?",
                    arrayOf(b.slotId.toString())
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
