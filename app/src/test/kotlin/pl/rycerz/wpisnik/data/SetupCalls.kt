package pl.rycerz.wpisnik.data

import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.RemoteAddress

/** Answers no when a server cannot send only the needed files. */
internal fun declining() = SetupDownload({ choice, _ -> choice.cancel() }, {})

/** One call of [SiteSetup.connect], for a test that answers it. */
internal class Connection(
    val address: RemoteAddress, val auth: Auth, val branch: String?, val download: SetupDownload, val stage: (SetupStage) -> Unit,
)

internal fun answering(sites: SiteStore, keys: HostKeyStore, answer: Connection.() -> ConnectOutcome): SiteSetup =
    object : SiteSetup(sites, keys) {
        override fun connect(
            address: RemoteAddress, auth: Auth, branch: String?, download: SetupDownload, stage: (SetupStage) -> Unit,
        ) = Connection(address, auth, branch, download, stage).answer()
    }

internal fun SiteSetup.connect(
    address: RemoteAddress, auth: Auth, branch: String? = null, stage: (SetupStage) -> Unit = {},
) = connect(address, auth, branch, declining(), stage)
