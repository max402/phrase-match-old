package dev.phrasematch.android.app

import dev.phrasematch.android.account.AccountSessionManager
import dev.phrasematch.android.account.OkHttpIdentityClient
import dev.phrasematch.android.network.ClientConfiguration
import dev.phrasematch.android.network.DeviceTokenStore
import dev.phrasematch.android.network.LookupTransport
import dev.phrasematch.android.network.OkHttpPhraseMatchClient

/** The durable-job lookup client of one backend (ticket #398).
 *
 *  One [LookupTransport.Jobs] exchange per lookup, carrying the
 *  installation's device token as its Bearer credential and, when the
 *  backend's [account] holds a live account session, that credential as
 *  `X-Session-Credential` on the submit only. A submit answered 401
 *  reports the credential it sent back to [account] through its
 *  `invalidate`, which clears the stored session only when it is still
 *  the one sent. */
fun lookupClient(
    configuration: ClientConfiguration,
    account: AccountSessionManager,
    deviceTokens: DeviceTokenStore,
): OkHttpPhraseMatchClient = OkHttpPhraseMatchClient(
    configuration = configuration,
    lookupTransport = LookupTransport.Jobs { deviceTokens.token() },
    accountCredential = { account.accountCredential() },
    onAccountRejected = { credential -> account.invalidate(credential) },
)

/** The identity client of one backend (ticket #398): the Google
 *  exchange and restore carry the installation's device token as
 *  `X-Device-Token` when the store yields one. */
fun identityClient(
    configuration: ClientConfiguration,
    deviceTokens: DeviceTokenStore,
): OkHttpIdentityClient = OkHttpIdentityClient(
    configuration = configuration,
    deviceToken = { deviceTokens.token() },
)
