package dev.phrasematch.android.network

/** Where the installation's device token comes from (GH-285, contract §4 of
 *  docs/plan/mvp-lookup-job-contract.md): the durable job routes prove
 *  ownership of a job with this client-generated token, sent as
 *  `Authorization: Bearer` on submit, status and replay alike.
 *
 *  The production implementation is
 *  [dev.phrasematch.android.account.KeystoreDeviceTokenStore], which keeps
 *  the token Keystore-encrypted under `noBackupFilesDir`; the settings
 *  DataStore never holds it, so the token follows the session and never
 *  reaches a plain preferences file. */
interface DeviceTokenStore {

    /** The device token, created on first use and the same for every later
     *  call. */
    suspend fun token(): String
}