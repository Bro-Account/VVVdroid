#include <jni.h>
#include <ibase.h>
#include <android/log.h>

#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <string>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

namespace {

struct CatalogHandle {
    // FB_API_HANDLE is `unsigned int` on this platform (not a pointer)
    isc_db_handle db = 0;
    isc_tr_handle tr = 0;
    // Cataloging write transaction (isc_tpb_write), separate from the read
    // transaction so browsing queries are untouched while a scan runs.
    isc_tr_handle writeTr = 0;
    // DSQL statements prepared once and re-executed per row by the scanner.
    // Freed automatically on commit, rollback and close (they are linked to
    // the write transaction, which lives for exactly one scan).
    struct Prepared {
        isc_stmt_handle stmt = 0;
        XSQLDA* sqlda = nullptr; // input descriptor, reused per execution
        std::string types;
    };
    std::vector<Prepared> prepared;
    // Attach/transaction failures return the handle to Kotlin so process-wide
    // ownership can retry detach instead of discarding a live attachment.
    std::string initializationError;
};

std::string fbErrorText(ISC_STATUS* status) {
    std::string msg;
    const ISC_STATUS* p = status;
    char buf[512];
    while (fb_interpret(buf, sizeof(buf), &p)) {
        if (!msg.empty()) msg += "; ";
        msg += buf;
    }
    if (msg.empty()) msg = "unknown Firebird error";
    return msg;
}

void throwJava(JNIEnv* env, const std::string& msg) {
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls != nullptr) env->ThrowNew(cls, msg.c_str());
}

void putDpbItem(char*& p, unsigned char item, const char* value, unsigned char len) {
    *p++ = static_cast<char>(item);
    *p++ = static_cast<char>(len);
    std::memcpy(p, value, len);
    p += len;
}

// Returns the string content of a fetched SQL_VARYING/SQL_TEXT column,
// or nullptr when the value is NULL.
jstring fetchedString(JNIEnv* env, const XSQLDA* sqlda, int i) {
    const XSQLVAR& var = sqlda->sqlvar[i];
    if (var.sqlind != nullptr && *var.sqlind < 0) return nullptr;
    // SQL_VARYING: 2-byte little-endian length prefix, then raw UTF-8 bytes;
    // CHAR (mask off the +1 "nullable" bit of sqltype) has no prefix
    bool isChar = (var.sqltype & ~1) == SQL_TEXT;
    unsigned short len = isChar ? var.sqllen
        : static_cast<unsigned short>(static_cast<unsigned char>(var.sqldata[0]) |
            (static_cast<unsigned short>(static_cast<unsigned char>(var.sqldata[1])) << 8));
    const char* data = var.sqldata + (isChar ? 0 : 2);
    return env->NewStringUTF(std::string(data, len).c_str());
}

// Runs a query whose result columns are all character types and returns the
// rows as String[][]; NULL values become Java null. Column buffers are bound
// as SQL_VARYING with the NULL indicator enabled (the +1 flag).
jobjectArray runStringQuery(JNIEnv* env, CatalogHandle* h, const char* sql,
                            const char* label) {
    ISC_STATUS_ARRAY status;
    isc_stmt_handle stmt = 0;

    // stub to learn the column count
    XSQLDA* sqlda = static_cast<XSQLDA*>(malloc(XSQLDA_LENGTH(1)));
    sqlda->sqln = 1;
    sqlda->version = 1;
    short boundCols = 0;

    auto releaseSqlda = [&]() {
        for (short i = 0; i < boundCols; ++i) {
            free(sqlda->sqlvar[i].sqldata);
            free(sqlda->sqlvar[i].sqlind);
        }
        free(sqlda);
        sqlda = nullptr;
    };
    auto releaseStatement = [&]() {
        if (stmt != 0) {
            ISC_STATUS_ARRAY ignored;
            isc_dsql_free_statement(ignored, &stmt, DSQL_drop);
            stmt = 0;
        }
    };

    if (isc_dsql_allocate_statement(status, &h->db, &stmt) ||
        isc_dsql_prepare(status, &h->tr, &stmt, 0, const_cast<char*>(sql), 3, sqlda)) {
        std::string err = fbErrorText(status);
        releaseSqlda();
        releaseStatement();
        throwJava(env, std::string(label) + ": " + err);
        return nullptr;
    }

    // reallocate for the real column count and describe
    if (sqlda->sqld > sqlda->sqln) {
        int cols = sqlda->sqld;
        free(sqlda);
        sqlda = static_cast<XSQLDA*>(malloc(XSQLDA_LENGTH(cols)));
        sqlda->sqln = cols;
        sqlda->version = 1;
        if (isc_dsql_describe(status, &stmt, 3, sqlda)) {
            std::string err = fbErrorText(status);
            releaseSqlda();
            releaseStatement();
            throwJava(env, std::string(label) + ": " + err);
            return nullptr;
        }
    }

    const short cols = sqlda->sqld;
    for (short i = 0; i < cols; ++i) {
        XSQLVAR& var = sqlda->sqlvar[i];
        var.sqltype = SQL_VARYING + 1; // +1 = fill the NULL indicator
        var.sqldata = static_cast<char*>(malloc(var.sqllen + 2));
        var.sqlind = static_cast<short*>(malloc(sizeof(short)));
    }
    boundCols = cols;

    std::vector<std::vector<std::string>> rows;
    std::string execError;
    if (isc_dsql_execute(status, &h->tr, &stmt, 3, nullptr) == 0) {
        while (true) {
            const ISC_STATUS fetched = isc_dsql_fetch(status, &stmt, 3, sqlda);
            if (fetched == 100) break; // end of stream
            if (fetched != 0) {
                execError = fbErrorText(status);
                break;
            }
            std::vector<std::string> row;
            for (short i = 0; i < cols; ++i) {
                const XSQLVAR& var = sqlda->sqlvar[i];
                if (var.sqlind != nullptr && *var.sqlind < 0) {
                    row.push_back("");
                    continue;
                }
                unsigned short len = static_cast<unsigned char>(var.sqldata[0]);
                len |= static_cast<unsigned short>(static_cast<unsigned char>(var.sqldata[1])) << 8;
                row.push_back(std::string(var.sqldata + 2, len));
            }
            rows.push_back(std::move(row));
        }
    } else {
        execError = fbErrorText(status);
    }

    releaseSqlda();
    releaseStatement();

    if (!execError.empty()) {
        throwJava(env, std::string(label) + ": " + execError);
        return nullptr;
    }

    jclass strArrayCls = env->FindClass("[Ljava/lang/String;");
    jclass stringCls = env->FindClass("java/lang/String");
    jobjectArray result = env->NewObjectArray(
        static_cast<jsize>(rows.size()), strArrayCls, nullptr);

    for (jsize r = 0; r < static_cast<jsize>(rows.size()); ++r) {
        jobjectArray rowArr = env->NewObjectArray(cols, stringCls, nullptr);
        for (short c = 0; c < cols; ++c) {
            jstring s = env->NewStringUTF(rows[r][c].c_str());
            env->SetObjectArrayElement(rowArr, c, s);
            env->DeleteLocalRef(s);
        }
        env->SetObjectArrayElement(result, r, rowArr);
        env->DeleteLocalRef(rowArr);
    }
    env->DeleteLocalRef(stringCls);
    env->DeleteLocalRef(strArrayCls);
    return result;
}

// Frees the per-execution parameter buffers bound by [bindParams]; NULL
// entries (set on failure inside an iteration) are skipped.
void freeBoundParams(XSQLDA* sqlda, short boundParams) {
    if (sqlda == nullptr) return;
    for (short i = 0; i < boundParams; ++i) {
        free(sqlda->sqlvar[i].sqldata);
        free(sqlda->sqlvar[i].sqlind);
    }
}

// Binds UTF-8 parameters into an already-described input XSQLDA, one type
// character per placeholder: 's' string, 'i' 64-bit integer, 't' timestamp
// text "YYYY-MM-DD HH:MM:SS", 'n' SQL NULL. Buffers are freshly allocated
// per call and must be released with [freeBoundParams] by the caller on
// both success and failure. Returns false with [error] set on a count
// mismatch, an unknown type character or a malformed timestamp.
bool bindParams(JNIEnv* env, XSQLDA* sqlda, jobjectArray jParams,
                const char* types, short* boundParams, std::string* error) {
    const jsize paramCount = jParams != nullptr ? env->GetArrayLength(jParams) : 0;
    const size_t typeCount = types != nullptr ? std::strlen(types) : 0;
    const short params = sqlda->sqld;
    if (params != paramCount || typeCount != static_cast<size_t>(paramCount)) {
        *error = "statement expects " + std::to_string(params) +
                 " parameters, got " + std::to_string(paramCount) +
                 " values / " + std::to_string(typeCount) + " types";
        return false;
    }
    for (short i = 0; i < params; ++i) {
        XSQLVAR& var = sqlda->sqlvar[i];
        const char type = types[i];
        var.sqldata = nullptr;
        var.sqlind = static_cast<short*>(malloc(sizeof(short)));
        *var.sqlind = 0;
        ++(*boundParams);

        jstring js = static_cast<jstring>(env->GetObjectArrayElement(jParams, i));
        const char* s = (js != nullptr) ? env->GetStringUTFChars(js, nullptr) : "";
        if (s == nullptr) {
            *error = "unreadable parameter value";
            if (js != nullptr) env->DeleteLocalRef(js);
            return false;
        }

        if (type == 'n') {
            var.sqltype = SQL_VARYING + 1;
            var.sqldata = static_cast<char*>(calloc(1, 2));
            *var.sqlind = -1;
        } else if (type == 'i') {
            const long long v = std::strtoll(s, nullptr, 10);
            var.sqltype = SQL_INT64 + 1;
            var.sqllen = sizeof(ISC_INT64);
            var.sqldata = static_cast<char*>(malloc(sizeof(ISC_INT64)));
            if (var.sqldata != nullptr) std::memcpy(var.sqldata, &v, sizeof(v));
        } else if (type == 't') {
            struct tm t = {};
            int y = 1900, mo = 1, d = 1, hh = 0, mi = 0, ss = 0;
            if (std::sscanf(s, "%d-%d-%d %d:%d:%d", &y, &mo, &d, &hh, &mi, &ss) < 3) {
                *error = "bad timestamp parameter: \"" + std::string(s) + "\"";
                env->ReleaseStringUTFChars(js, s);
                env->DeleteLocalRef(js);
                return false;
            }
            t.tm_year = y - 1900; t.tm_mon = mo - 1; t.tm_mday = d;
            t.tm_hour = hh; t.tm_min = mi; t.tm_sec = ss;
            ISC_TIMESTAMP ts;
            // Field-mapping conversion (days/microseconds since epoch
            // anchors), no timezone involved: the value round-trips with
            // the text CASTs used everywhere else.
            isc_encode_timestamp(&t, &ts);
            var.sqltype = SQL_TIMESTAMP + 1;
            var.sqllen = sizeof(ISC_TIMESTAMP);
            var.sqldata = static_cast<char*>(malloc(sizeof(ISC_TIMESTAMP)));
            if (var.sqldata != nullptr) std::memcpy(var.sqldata, &ts, sizeof(ts));
        } else if (type == 's') {
            const size_t len = std::strlen(s);
            var.sqltype = SQL_VARYING + 1;
            var.sqldata = static_cast<char*>(malloc(len + 2));
            if (var.sqldata != nullptr) {
                var.sqldata[0] = static_cast<char>(len & 0xFF);
                var.sqldata[1] = static_cast<char>((len >> 8) & 0xFF);
                std::memcpy(var.sqldata + 2, s, len);
            }
        } else {
            *error = std::string("unknown parameter type '") + type + "'";
            env->ReleaseStringUTFChars(js, s);
            env->DeleteLocalRef(js);
            return false;
        }

        env->ReleaseStringUTFChars(js, s);
        env->DeleteLocalRef(js);
    }
    return true;
}

// Reads [inserts, updates, deletes] from a statement's
// isc_info_sql_records cluster. The canonical info-buffer decoder is
// isc_vax_integer (items are <token><2-byte length><value>).
bool statementCounts(isc_stmt_handle stmt, int counts[3]) {
    counts[0] = counts[1] = counts[2] = 0;
    const char request[] = {isc_info_sql_records};
    char info[64];
    ISC_STATUS_ARRAY status;
    if (isc_dsql_sql_info(status, &stmt, sizeof(request), request,
                          sizeof(info), info)) {
        return false;
    }
    if (static_cast<unsigned char>(info[0]) != isc_info_sql_records) return true;
    const int cluster = isc_vax_integer(info + 1, 2);
    int i = 3;
    const int end = 3 + cluster;
    while (i + 3 <= end && i + 3 < static_cast<int>(sizeof(info))) {
        const int token = static_cast<unsigned char>(info[i]);
        if (token == isc_info_end) break;
        const int len = isc_vax_integer(info + i + 1, 2);
        const int value = (len >= 4) ? isc_vax_integer(info + i + 3, 4) : 0;
        if (token == isc_info_req_insert_count) counts[0] = value;
        else if (token == isc_info_req_update_count) counts[1] = value;
        else if (token == isc_info_req_delete_count) counts[2] = value;
        i += 3 + len;
    }
    return true;
}

// Frees all prepared statements of a handle; they are linked to the write
// transaction, whose lifetime is exactly one scan.
void dropPrepared(CatalogHandle* h) {
    for (auto& p : h->prepared) {
        if (p.stmt != 0) {
            ISC_STATUS_ARRAY ignored;
            isc_dsql_free_statement(ignored, &p.stmt, DSQL_drop);
        }
        free(p.sqlda);
    }
    h->prepared.clear();
}

} // namespace

extern "C" {

// ---------------------------------------------------------------------------
// openCatalog(dbPath, firebirdHome, attachMode) -> handle
//
// Attaches the catalog with a read-only transaction (isc_tpb_read_only), so
// no garbage collection or record-version writes are triggered by us.
//
// IMPORTANT: Firebird has no per-connection read-only attach. A database is
// provably immutable (engine writes nothing at all) only when its header page
// carries the persistent read-only flag (hdr_read_only, set once e.g. with
// "gfix -mode read_only"). dbReadOnly() below reports that state so the app
// can warn when the catalog is read-write and may be modified on open.
// Attach/transaction errors are returned through initializationError rather
// than discarding a partially attached handle; Kotlin owns its cleanup.
//
// attachMode (mirrors the desktop CFirebirdDB::SetReadOnly, which flips the
// header's read-only flag purely through the attach DPB, item
// isc_dpb_set_db_readonly = 64):
//   0 = plain attach; the header flag governs (the only mode for viewing —
//       attaching a flagged catalog then provably writes nothing);
//   1 = force read-write: the engine rewrites hdr_read_only as part of this
//       attach, which requires exclusive access (a second live attachment
//       fails with "in use") — the scanner's RO->RW flip;
//   2 = force read-only: restores the flag after a scan (RW->RO).
// ---------------------------------------------------------------------------
static jlong attachCatalog(JNIEnv* env, jstring jDbPath, jstring jFirebirdHome,
                           jint jAttachMode, const char* user, const char* password) {
    const char* dbPath = env->GetStringUTFChars(jDbPath, nullptr);
    const char* fbHome = env->GetStringUTFChars(jFirebirdHome, nullptr);

    // The embedded engine finds its conf/msg/tzdata files via FIREBIRD.
    // The lock manager and temporary storage need writable directories of
    // their own — on Android the compiled-in default (/data/local/tmp) is
    // inaccessible, so point both into the home dir (same layout the AAR's
    // own helper uses: <home>/tmp, <home>/lock).
    setenv("FIREBIRD", fbHome, 1);
    std::string tmpDir = std::string(fbHome) + "/tmp";
    std::string lockDir = std::string(fbHome) + "/lock";
    mkdir(tmpDir.c_str(), 0755);
    mkdir(lockDir.c_str(), 0755);
    setenv("FIREBIRD_TMP", tmpDir.c_str(), 1);
    setenv("FIREBIRD_LOCK", lockDir.c_str(), 1);

    char dpb[256];
    char* p = dpb;
    *p++ = isc_dpb_version1;
    putDpbItem(p, isc_dpb_utf8_filename, "\x01", 1);
    putDpbItem(p, isc_dpb_lc_ctype, "UTF8", 4);
    putDpbItem(p, isc_dpb_user_name, user,
               static_cast<unsigned char>(strlen(user)));
    // Embedded attaches need no password; a server does.
    if (password != nullptr && password[0] != '\0') {
        putDpbItem(p, isc_dpb_password, password,
                   static_cast<unsigned char>(strlen(password)));
    }
    // Remote attaches only: fail fast on an unreachable server instead of
    // waiting for the platform's default TCP timeout.
    if (password != nullptr) {
        static const char connectTimeout[] = "15";
        putDpbItem(p, isc_dpb_connect_timeout, connectTimeout,
                   sizeof(connectTimeout) - 1);
    }
    // The mode flip travels in the attach DPB (same mechanism as the
    // desktop's CFirebirdDB::SetReadOnly -> ibpp database.cpp): the engine
    // rewrites the header flag as part of the attach, which is why it needs
    // exclusive access. Plain viewing attaches never send the item.
    if (jAttachMode == 1 || jAttachMode == 2) {
        const char modeByte = (jAttachMode == 2) ? 1 : 0;
        putDpbItem(p, isc_dpb_set_db_readonly, &modeByte, 1);
    }

    ISC_STATUS_ARRAY status;
    auto* h = new CatalogHandle();
    if (isc_attach_database(status, 0, const_cast<char*>(dbPath), &h->db,
                            static_cast<short>(p - dpb), dpb)) {
        h->initializationError = "attach failed: " + fbErrorText(status);
        env->ReleaseStringUTFChars(jDbPath, dbPath);
        env->ReleaseStringUTFChars(jFirebirdHome, fbHome);
        return static_cast<jlong>(reinterpret_cast<intptr_t>(h));
    }

    // isc_tpb_read = read-only transaction (there is no isc_tpb_read_only)
    static const char tpb[] = {isc_tpb_version1, isc_tpb_read,
                               isc_tpb_concurrency, isc_tpb_wait};
    if (isc_start_transaction(status, &h->tr, 1, &h->db, sizeof(tpb), tpb)) {
        h->initializationError = "start transaction failed: " + fbErrorText(status);
        env->ReleaseStringUTFChars(jDbPath, dbPath);
        env->ReleaseStringUTFChars(jFirebirdHome, fbHome);
        return static_cast<jlong>(reinterpret_cast<intptr_t>(h));
    }

    env->ReleaseStringUTFChars(jDbPath, dbPath);
    env->ReleaseStringUTFChars(jFirebirdHome, fbHome);
    return static_cast<jlong>(reinterpret_cast<intptr_t>(h));
}

JNIEXPORT jlong JNICALL
Java_com_vvvdroid_app_CatalogDb_openCatalog(JNIEnv* env, jclass, jstring jDbPath,
                                            jstring jFirebirdHome, jint jAttachMode) {
    return attachCatalog(env, jDbPath, jFirebirdHome, jAttachMode, "SYSDBA", nullptr);
}

// A remote catalog: plain attach (never the read-only-mode DPB item - the
// flag belongs to the server's database, not to one client) with the
// user's credentials. The connection string is "<host>[/<port>]:<db>".
JNIEXPORT jlong JNICALL
Java_com_vvvdroid_app_CatalogDb_openServerCatalog(JNIEnv* env, jclass, jstring jDbPath,
                                                  jstring jFirebirdHome, jstring jUser,
                                                  jstring jPassword) {
    const char* user = env->GetStringUTFChars(jUser, nullptr);
    const char* password = env->GetStringUTFChars(jPassword, nullptr);
    jlong result = attachCatalog(env, jDbPath, jFirebirdHome, 0, user, password);
    env->ReleaseStringUTFChars(jUser, user);
    env->ReleaseStringUTFChars(jPassword, password);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_vvvdroid_app_CatalogDb_initializationError(JNIEnv* env, jclass, jlong jHandle) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr) {
        throwJava(env, "catalog not open");
        return nullptr;
    }
    if (h->initializationError.empty()) return nullptr;
    return env->NewStringUTF(h->initializationError.c_str());
}

// ---------------------------------------------------------------------------
// dbVersion(handle) -> e.g. "23", "24" or "25" (ODS 13 schema versions;
// all readable. The desktop upgrades older schemas; 25 adds the nullable
// VOLUMES.TOTAL_SPACE/FREE_SPACE columns. The app reports whatever the
// catalog stores and never enforces a fixed number.)
// ---------------------------------------------------------------------------
JNIEXPORT jstring JNICALL
Java_com_vvvdroid_app_CatalogDb_dbVersion(JNIEnv* env, jclass, jlong jHandle) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->db == 0) {
        throwJava(env, "catalog not open");
        return nullptr;
    }

    static const char* SQL =
        "SELECT CAST(DB_VERSION AS VARCHAR(8)) FROM SERVICE WHERE SERVICE_ID = 1";

    ISC_STATUS_ARRAY status;
    isc_stmt_handle stmt = 0;

    XSQLDA* sqlda = static_cast<XSQLDA*>(malloc(XSQLDA_LENGTH(1)));
    sqlda->sqln = 1;
    sqlda->version = 1;
    short boundCols = 0;

    auto releaseSqlda = [&]() {
        for (short i = 0; i < boundCols; ++i) {
            free(sqlda->sqlvar[i].sqldata);
            free(sqlda->sqlvar[i].sqlind);
        }
        free(sqlda);
        sqlda = nullptr;
    };
    auto releaseStatement = [&]() {
        if (stmt != 0) {
            ISC_STATUS_ARRAY ignored;
            isc_dsql_free_statement(ignored, &stmt, DSQL_drop);
            stmt = 0;
        }
    };

    if (isc_dsql_allocate_statement(status, &h->db, &stmt) ||
        isc_dsql_prepare(status, &h->tr, &stmt, 0, const_cast<char*>(SQL), 3, sqlda)) {
        std::string err = fbErrorText(status);
        releaseSqlda();
        releaseStatement();
        throwJava(env, "dbVersion: " + err);
        return nullptr;
    }

    // single VARCHAR column -> allocate the buffer, add the NULL indicator
    XSQLVAR& var = sqlda->sqlvar[0];
    var.sqltype = SQL_VARYING + 1; // +1 = fill the NULL indicator
    var.sqldata = static_cast<char*>(malloc(var.sqllen + 2));
    var.sqlind = static_cast<short*>(malloc(sizeof(short)));
    boundCols = 1;

    jstring result = nullptr;
    const ISC_STATUS executed = isc_dsql_execute(status, &h->tr, &stmt, 3, nullptr);
    if (executed != 0) {
        releaseSqlda();
        releaseStatement();
        throwJava(env, "dbVersion: " + fbErrorText(status));
        return nullptr;
    }
    const ISC_STATUS fetched = isc_dsql_fetch(status, &stmt, 3, sqlda);
    if (fetched == 0) {
        result = fetchedString(env, sqlda, 0);
    } else if (fetched != 100) {
        // 100 = end of stream (no row) -> empty catalog, not an error.
        releaseSqlda();
        releaseStatement();
        throwJava(env, "dbVersion: " + fbErrorText(status));
        return nullptr;
    }

    releaseSqlda();
    releaseStatement();
    return result;
}

// ---------------------------------------------------------------------------
// listVolumes(handle) -> Array<Array<String?>>
// row = [id, name, description, physicalPath, catalogDate, lastUpdateDate]
// ---------------------------------------------------------------------------
JNIEXPORT jobjectArray JNICALL
Java_com_vvvdroid_app_CatalogDb_listVolumes(JNIEnv* env, jclass, jlong jHandle) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->db == 0) {
        throwJava(env, "catalog not open");
        return nullptr;
    }

    // Everything is fetched as VARCHAR so one uniform code path handles all
    // columns (the desktop UI does the same formatting).
    static const char* SQL =
        "SELECT CAST(VOLUME_ID AS VARCHAR(20)), VOLUME_NAME, VOLUME_DESCRIPTION, "
        "PHYSICAL_PATH, CAST(CATALOG_DATE AS VARCHAR(32)), "
        "CAST(LAST_UPDATE_DATE AS VARCHAR(32)) "
        "FROM VOLUMES ORDER BY UPPER(VOLUME_NAME)";

    return runStringQuery(env, h, SQL, "listVolumes");
}

// ---------------------------------------------------------------------------
// nativeQuery(handle, sql) -> Array<Array<String?>>
//
// Generic string-only query used for browsing. Every selected column must be
// a character type (CAST numbers/timestamps); NULL values come back as Java
// null. SQL is built in Kotlin from database-supplied numeric ids only.
// ---------------------------------------------------------------------------
JNIEXPORT jobjectArray JNICALL
Java_com_vvvdroid_app_CatalogDb_nativeQuery(JNIEnv* env, jclass, jlong jHandle, jstring jSql) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->db == 0) {
        throwJava(env, "catalog not open");
        return nullptr;
    }

    const char* sql = env->GetStringUTFChars(jSql, nullptr);
    jobjectArray result = runStringQuery(env, h, sql, "query");
    env->ReleaseStringUTFChars(jSql, sql);
    return result;
}

// ---------------------------------------------------------------------------
// Write bridge for the cataloging scanner (0.8-dev round).
//
// beginWrite(handle) starts a dedicated isc_tpb_write transaction on the
// current attachment; executeUpdate() runs parameterized DML on it and
// reports [inserts, updates, deletes] from isc_info_sql_records;
// commitWrite()/rollbackWrite() finish it. All calls must run on the single
// database worker, like every other native call.
//
// Parameters are bound with one type character per placeholder:
//   's' string, 'i' 64-bit integer, 't' "YYYY-MM-DD HH:MM:SS" timestamp,
//   'n' SQL NULL.
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_com_vvvdroid_app_CatalogDb_beginWrite(JNIEnv* env, jclass, jlong jHandle) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->db == 0) {
        throwJava(env, "catalog not open");
        return;
    }
    if (h->writeTr != 0) {
        throwJava(env, "a write transaction is already active");
        return;
    }
    // Same shape as the read transaction, but isc_tpb_write.
    static const char tpb[] = {isc_tpb_version1, isc_tpb_write,
                               isc_tpb_concurrency, isc_tpb_wait};
    ISC_STATUS_ARRAY status;
    if (isc_start_transaction(status, &h->writeTr, 1, &h->db, sizeof(tpb), tpb)) {
        h->writeTr = 0;
        throwJava(env, "beginWrite: " + fbErrorText(status));
    }
}

JNIEXPORT void JNICALL
Java_com_vvvdroid_app_CatalogDb_commitWrite(JNIEnv* env, jclass, jlong jHandle) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->writeTr == 0) {
        throwJava(env, "no write transaction");
        return;
    }
    ISC_STATUS_ARRAY status;
    dropPrepared(h);
    if (isc_commit_transaction(status, &h->writeTr)) {
        // Keep writeTr on failure so the caller can still roll back.
        throwJava(env, "commitWrite: " + fbErrorText(status));
        return;
    }
    h->writeTr = 0;
}

JNIEXPORT void JNICALL
Java_com_vvvdroid_app_CatalogDb_rollbackWrite(JNIEnv* env, jclass, jlong jHandle) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->writeTr == 0) {
        throwJava(env, "no write transaction");
        return;
    }
    ISC_STATUS_ARRAY status;
    dropPrepared(h);
    if (isc_rollback_transaction(status, &h->writeTr)) {
        throwJava(env, "rollbackWrite: " + fbErrorText(status));
        return;
    }
    h->writeTr = 0;
}

// executeUpdate(handle, sql, params, types) -> int[3] {inserts, updates,
// deletes}. Prepares, binds, executes and drops in one call — fine for
// one-shot DML; the scanner uses prepareUpdate/executePrepared for rows.
JNIEXPORT jintArray JNICALL
Java_com_vvvdroid_app_CatalogDb_executeUpdate(JNIEnv* env, jclass, jlong jHandle,
                                             jstring jSql, jobjectArray jParams,
                                             jstring jTypes) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->db == 0) {
        throwJava(env, "catalog not open");
        return nullptr;
    }
    if (h->writeTr == 0) {
        throwJava(env, "executeUpdate: no write transaction");
        return nullptr;
    }

    const char* sql = env->GetStringUTFChars(jSql, nullptr);
    const char* types = env->GetStringUTFChars(jTypes, nullptr);
    ISC_STATUS_ARRAY status;
    isc_stmt_handle stmt = 0;

    // Reused for the input describe: prepare reports the output columns
    // (none for DML), describe_bind then reports the input parameters.
    XSQLDA* sqlda = static_cast<XSQLDA*>(malloc(XSQLDA_LENGTH(1)));
    sqlda->sqln = 1;
    sqlda->version = 1;
    short bound = 0;
    std::string error;

    auto fail = [&](const std::string& msg) {
        freeBoundParams(sqlda, bound);
        free(sqlda);
        if (stmt != 0) {
            ISC_STATUS_ARRAY ignored;
            isc_dsql_free_statement(ignored, &stmt, DSQL_drop);
        }
        env->ReleaseStringUTFChars(jSql, sql);
        env->ReleaseStringUTFChars(jTypes, types);
        throwJava(env, "executeUpdate: " + msg);
    };

    if (isc_dsql_allocate_statement(status, &h->db, &stmt) ||
        isc_dsql_prepare(status, &h->writeTr, &stmt, 0,
                         const_cast<char*>(sql), 3, sqlda)) {
        fail(fbErrorText(status));
        return nullptr;
    }
    if (isc_dsql_describe_bind(status, &stmt, 3, sqlda)) {
        fail(fbErrorText(status));
        return nullptr;
    }
    if (sqlda->sqld > sqlda->sqln) {
        const int params = sqlda->sqld;
        free(sqlda);
        sqlda = static_cast<XSQLDA*>(malloc(XSQLDA_LENGTH(params)));
        sqlda->sqln = params;
        sqlda->version = 1;
        if (isc_dsql_describe_bind(status, &stmt, 3, sqlda)) {
            fail(fbErrorText(status));
            return nullptr;
        }
    }
    if (!bindParams(env, sqlda, jParams, types, &bound, &error)) {
        fail(error);
        return nullptr;
    }
    if (isc_dsql_execute(status, &h->writeTr, &stmt, 3, sqlda)) {
        fail(fbErrorText(status));
        return nullptr;
    }
    int counts[3];
    const bool counted = statementCounts(stmt, counts);
    freeBoundParams(sqlda, bound);
    free(sqlda);
    if (stmt != 0) {
        ISC_STATUS_ARRAY ignored;
        isc_dsql_free_statement(ignored, &stmt, DSQL_drop);
    }
    env->ReleaseStringUTFChars(jSql, sql);
    env->ReleaseStringUTFChars(jTypes, types);
    if (!counted) {
        throwJava(env, "executeUpdate: counts unavailable");
        return nullptr;
    }

    jintArray out = env->NewIntArray(3);
    env->SetIntArrayRegion(out, 0, 3, counts);
    return out;
}

// prepareUpdate(handle, sql, types) -> statement index. Prepares the
// statement once on the write transaction; the scanner re-executes it with
// executePrepared for every row (no per-row prepare/describe). Statements
// are freed automatically on commit, rollback and close.
JNIEXPORT jint JNICALL
Java_com_vvvdroid_app_CatalogDb_prepareUpdate(JNIEnv* env, jclass, jlong jHandle,
                                              jstring jSql, jstring jTypes) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->db == 0) {
        throwJava(env, "catalog not open");
        return -1;
    }
    if (h->writeTr == 0) {
        throwJava(env, "prepareUpdate: no write transaction");
        return -1;
    }

    const char* sql = env->GetStringUTFChars(jSql, nullptr);
    const char* types = env->GetStringUTFChars(jTypes, nullptr);
    ISC_STATUS_ARRAY status;
    isc_stmt_handle stmt = 0;
    XSQLDA* sqlda = static_cast<XSQLDA*>(malloc(XSQLDA_LENGTH(1)));
    sqlda->sqln = 1;
    sqlda->version = 1;

    auto fail = [&](const std::string& msg) {
        free(sqlda);
        if (stmt != 0) {
            ISC_STATUS_ARRAY ignored;
            isc_dsql_free_statement(ignored, &stmt, DSQL_drop);
        }
        env->ReleaseStringUTFChars(jSql, sql);
        env->ReleaseStringUTFChars(jTypes, types);
        throwJava(env, "prepareUpdate: " + msg);
    };

    if (isc_dsql_allocate_statement(status, &h->db, &stmt) ||
        isc_dsql_prepare(status, &h->writeTr, &stmt, 0,
                         const_cast<char*>(sql), 3, sqlda)) {
        fail(fbErrorText(status));
        return -1;
    }
    if (isc_dsql_describe_bind(status, &stmt, 3, sqlda)) {
        fail(fbErrorText(status));
        return -1;
    }
    if (sqlda->sqld > sqlda->sqln) {
        const int params = sqlda->sqld;
        free(sqlda);
        sqlda = static_cast<XSQLDA*>(malloc(XSQLDA_LENGTH(params)));
        sqlda->sqln = params;
        sqlda->version = 1;
        if (isc_dsql_describe_bind(status, &stmt, 3, sqlda)) {
            fail(fbErrorText(status));
            return -1;
        }
    }

    CatalogHandle::Prepared prepared;
    prepared.stmt = stmt;
    prepared.sqlda = sqlda;
    prepared.types = (types != nullptr) ? types : "";
    h->prepared.push_back(prepared);

    env->ReleaseStringUTFChars(jSql, sql);
    env->ReleaseStringUTFChars(jTypes, types);
    return static_cast<jint>(h->prepared.size() - 1);
}

// executePrepared(handle, statement, params) -> int[3] counts; binds fresh
// parameter values into the stored input descriptor and executes.
JNIEXPORT jintArray JNICALL
Java_com_vvvdroid_app_CatalogDb_executePrepared(JNIEnv* env, jclass, jlong jHandle,
                                                jint jStatement, jobjectArray jParams) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->db == 0) {
        throwJava(env, "catalog not open");
        return nullptr;
    }
    if (h->writeTr == 0) {
        throwJava(env, "executePrepared: no write transaction");
        return nullptr;
    }
    if (jStatement < 0 || jStatement >= static_cast<jint>(h->prepared.size())) {
        throwJava(env, "executePrepared: no such statement");
        return nullptr;
    }
    CatalogHandle::Prepared& p = h->prepared[jStatement];

    short bound = 0;
    std::string error;
    if (!bindParams(env, p.sqlda, jParams, p.types.c_str(), &bound, &error)) {
        freeBoundParams(p.sqlda, bound);
        throwJava(env, "executePrepared: " + error);
        return nullptr;
    }
    ISC_STATUS_ARRAY status;
    if (isc_dsql_execute(status, &h->writeTr, &p.stmt, 3, p.sqlda)) {
        freeBoundParams(p.sqlda, bound);
        throwJava(env, "executePrepared: " + fbErrorText(status));
        return nullptr;
    }
    int counts[3];
    const bool counted = statementCounts(p.stmt, counts);
    freeBoundParams(p.sqlda, bound);
    if (!counted) {
        throwJava(env, "executePrepared: counts unavailable");
        return nullptr;
    }

    jintArray out = env->NewIntArray(3);
    env->SetIntArrayRegion(out, 0, 3, counts);
    return out;
}

// ---------------------------------------------------------------------------
// dbReadOnly(handle) -> true when the catalog's header page carries the
// persistent read-only flag (hdr_read_only) => the engine provably writes
// nothing. false = read-write database: opening it may modify the file.
// ---------------------------------------------------------------------------
JNIEXPORT jboolean JNICALL
Java_com_vvvdroid_app_CatalogDb_dbReadOnly(JNIEnv* env, jclass, jlong jHandle) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr || h->db == 0) {
        throwJava(env, "catalog not open");
        return JNI_FALSE;
    }

    static const char request[] = {isc_info_db_read_only, isc_info_end};
    char buffer[16];
    ISC_STATUS_ARRAY status;
    if (isc_database_info(status, &h->db, sizeof(request), request,
                          sizeof(buffer), buffer)) {
        throwJava(env, "dbReadOnly: " + fbErrorText(status));
        return JNI_FALSE;
    }

    // one info item: <byte item> <2-byte length> <value bytes>; the
    // canonical decoder is isc_vax_integer (little-endian, like every info
    // buffer value).
    if (buffer[0] == isc_info_db_read_only) {
        const int len = isc_vax_integer(buffer + 1, 2);
        if (len >= 1)
            return buffer[3] ? JNI_TRUE : JNI_FALSE;
    }
    return JNI_FALSE;
}

// ---------------------------------------------------------------------------
// nativeHeader(path) -> int[5] = {pagType, hdrFlags, pageSize, odsMajor, odsMinor}
//
// Reads the database header page directly, without attaching an engine. This
// is what makes a safe open decision possible: attaching an RW catalog already
// modifies it, so the read-only flag has to be inspected before any attach.
//
// Layout (Firebird ODS 13, src/jrd/ods.h, offsetof asserts):
//   0   pag_type        (1 = pag_header)
//   16  hdr_page_size
//   18  hdr_ods_version (low byte = major)
//   42  hdr_flags       (0x20 = hdr_read_only, 0x02 = force write,
//                        0x10 = SQL dialect 3)
//   64  hdr_ods_minor
// The header page is stored in little-endian byte order on the ABIs we ship.
// Returns pagType = -1 when the file is missing/unreadable/not a database.
// ---------------------------------------------------------------------------
JNIEXPORT jintArray JNICALL
Java_com_vvvdroid_app_CatalogDb_nativeHeader(JNIEnv* env, jclass, jstring jPath) {
    const char* path = env->GetStringUTFChars(jPath, nullptr);

    unsigned char buf[132];
    int n = -1;
    int fd = open(path, O_RDONLY);
    if (fd >= 0) {
        n = static_cast<int>(pread(fd, buf, sizeof(buf), 0));
        close(fd);
    }
    env->ReleaseStringUTFChars(jPath, path);

    jint vals[5] = {-1, 0, 0, 0, 0};
    // 66 bytes cover everything up to hdr_end; a valid header page always
    // carries at least that much data.
    if (n >= 66 && buf[0] == 1) {
        const unsigned short flags    = static_cast<unsigned short>(buf[42] | (buf[43] << 8));
        const unsigned short pageSize = static_cast<unsigned short>(buf[16] | (buf[17] << 8));
        const unsigned short ods      = static_cast<unsigned short>(buf[18] | (buf[19] << 8));
        const unsigned short odsMinor = static_cast<unsigned short>(buf[64] | (buf[65] << 8));
        if (pageSize >= 4096 && pageSize <= 32768 && (pageSize & (pageSize - 1)) == 0) {
            vals[0] = 1;
            vals[1] = flags;
            vals[2] = pageSize;
            vals[3] = ods & 0xFF;
            vals[4] = odsMinor & 0x7F;
        }
    }

    jintArray out = env->NewIntArray(5);
    env->SetIntArrayRegion(out, 0, 5, vals);
    return out;
}

// ---------------------------------------------------------------------------
// closeCatalog(handle)
// ---------------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_com_vvvdroid_app_CatalogDb_closeCatalog(JNIEnv* env, jclass, jlong jHandle) {
    auto* h = reinterpret_cast<CatalogHandle*>(static_cast<intptr_t>(jHandle));
    if (h == nullptr) return;
    ISC_STATUS_ARRAY status;
    // An unfinished scan transaction is rolled back with the read one.
    if (h->writeTr != 0 && isc_rollback_transaction(status, &h->writeTr) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, "VVVdroid", "write rollback: %s",
                            fbErrorText(status).c_str());
    }
    dropPrepared(h);
    if (h->tr != 0 && isc_rollback_transaction(status, &h->tr) != 0) {
        // Detach still performs transaction cleanup; report the rollback
        // failure but do not lose the database handle because of it.
        __android_log_print(ANDROID_LOG_ERROR, "VVVdroid", "rollback: %s",
                            fbErrorText(status).c_str());
    }
    if (h->db != 0 && isc_detach_database(status, &h->db) != 0) {
        // Keep the native handle alive on failure. The caller must not delete
        // a private copy while the engine can still be attached to it.
        throwJava(env, "detach failed: " + fbErrorText(status));
        return;
    }
    delete h;
}

} // extern "C"
