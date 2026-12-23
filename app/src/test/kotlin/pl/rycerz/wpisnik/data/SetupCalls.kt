package pl.rycerz.wpisnik.data

import pl.rycerz.wpisnik.core.git.Auth
import pl.rycerz.wpisnik.core.git.RemoteAddress

/** Answers no when a server cannot send only the needed files. */
internal fun declining() = SetupDownload({ choice, _ -> choice.cancel() }, {})

internal fun SiteSetup.connect(
    address: RemoteAddress, auth: Auth, branch: String? = null, stage: (SetupStage) -> Unit = {},
) = connect(address, auth, branch, declining(), stage)
