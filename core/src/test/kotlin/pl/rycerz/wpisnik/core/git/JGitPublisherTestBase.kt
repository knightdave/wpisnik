package pl.rycerz.wpisnik.core.git

import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File

abstract class JGitPublisherTestBase(protected val transport: String) {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val timeout: Timeout = Timeout.seconds(120)
    protected lateinit var server: GitTestServer
    protected lateinit var site: SiteRepo
    protected val key = SshKeys.generateEd25519("test@wpisnik")
    protected val offers = mutableListOf<HostKeyOffer>()
    protected val trustAll = HostKeyTrust { offers += it; true }

    @Before fun setUp() {
        server = GitTestServer(tmp.newFolder("srv"))
        site = SiteRepoBuilder.build(server.root, "site")
        server.authorize(key.publicLine)
    }
    @After fun tearDown() {
        if (::server.isInitialized) server.close()
    }

    protected fun remote(repo: String = "site", user: String = GitTestServer.WRITER, password: String = GitTestServer.WRITER_PASSWORD, sshKey: ByteArray = key.privateKey) =
        if (transport == "http") RemoteSpec(server.httpUrl(repo), null, Auth.Password(user, password.toCharArray()))
        else RemoteSpec(server.sshUrl(repo), null, Auth.SshKey(sshKey))
    protected fun repo(dir: File) = FileRepositoryBuilder().setGitDir(dir).setBare().build()
}
