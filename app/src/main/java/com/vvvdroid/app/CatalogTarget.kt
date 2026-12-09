package com.vvvdroid.app

/** What a catalog session points at: a local file or a Firebird server.
 *  The session and everything browsing it are shared; only the open flow,
 *  the attach call and (later) the scan engine branch on the type. */
sealed interface CatalogTarget {
    data class Local(val path: String) : CatalogTarget

    /** A remote catalog: VVVdroid is a Firebird client, the server is
     *  external (never started by this app). */
    data class Server(
        val host: String,
        val port: String?,
        val database: String,
        val user: String,
        val password: String,
    ) : CatalogTarget {
        /** Firebird connection string: "<host>[/<port>]:<database>". */
        val connectionString: String
            get() = buildString {
                append(host)
                port?.takeIf { it.isNotBlank() }?.let { append('/').append(it) }
                append(':').append(database)
            }

        /** Last component of the server-side database name or alias. */
        val displayName: String
            get() = database.substringAfterLast('\\').substringAfterLast('/')
                .ifBlank { database }
    }
}
