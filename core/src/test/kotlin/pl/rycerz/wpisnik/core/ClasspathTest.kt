package pl.rycerz.wpisnik.core

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.*
import org.junit.Test

class ClasspathTest {
    @Test fun gitStackIsTheChosenOneAndNothingElse() {
        val cp = System.getProperty("java.class.path")
        assertTrue(cp, cp.contains("org.eclipse.jgit-7.8.1.202611041320-r.jar"))
        assertTrue(cp, cp.contains("sshd-osgi-2.19.0.jar"))
        assertTrue(cp, cp.contains("eddsa-0.3.0.jar"))
        assertFalse(cp, cp.contains("sshd-sftp"))
        assertFalse(cp, cp.contains("bcprov"))
    }

    @Test fun testJvmHasAPrivateHomeAndTempInTheBuildDirectory() {
        val home = File(System.getProperty("user.home")); val tmp = File(System.getProperty("java.io.tmpdir"))
        assertTrue(home.path, home.isAbsolute && home.name == "home" && home.isDirectory)
        assertEquals(File(home.parentFile, "tmp"), tmp)
        assertTrue(tmp.path, tmp.isDirectory)
        val root = home.parentFile
        assertEquals("wpisnik-test", root.parentFile.name)
        assertEquals(File("build").absoluteFile, root.parentFile.parentFile)
        assertTrue(root.name, root.name.matches(Regex("core-test-\\d+")))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(root.toPath())))
        assertEquals(setOf("PATH", "HOME", "LC_ALL", "TZ"), System.getenv().keys)
        assertEquals(home.path, System.getenv("HOME"))
        assertEquals("C", System.getenv("LC_ALL"))
        assertEquals("UTC", System.getenv("TZ"))
    }
}
