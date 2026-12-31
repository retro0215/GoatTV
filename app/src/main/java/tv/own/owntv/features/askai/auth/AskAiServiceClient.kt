package tv.own.owntv.features.askai.auth

import tv.own.owntv.features.askai.AskAiEngine
import tv.own.owntv.features.askai.AskAiRemoteDeps
import tv.own.owntv.rooms.BrandResolver

/**
 * The customer apps' client of the production Ask AI service. The identity sent is this app's own: its brand and its
 * real package name, which the service checks against the hardware-attested package and signing certificate. A build
 * that is not one of the four genuine apps, or is signed with another key, gets no session.
 */
internal fun askAiServiceEngine(deps: AskAiRemoteDeps, url: String): AskAiEngine {
    val brand = BrandResolver.resolveBrandId()
    val installId = AskAiInstallId(deps.context)
    return RemoteAskAiEngine(
        AskAiAuthClient(
            transport = OkHttpAskAiTransport(url, deps.http),
            keys = KeystoreAskAiKeyFactory(),
            identity = { AskAiIdentity(brand, deps.context.packageName, installId.get()) },
            claim = {
                val (source, status) = deps.subscription(true)
                AskAiClaims.from(brand, source, status, System.currentTimeMillis())
            },
            hasPlaylist = { deps.subscription(false).first != null },
        ),
    )
}
