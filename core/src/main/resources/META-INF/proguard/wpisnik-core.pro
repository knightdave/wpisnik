# JGit, Apache MINA sshd and net.i2p eddsa on Android. Applied by every app module that depends on :core.
-keep class org.apache.sshd.common.** { *; }
-keep class net.i2p.crypto.eddsa.** { *; }
-keep class * extends org.eclipse.jgit.nls.TranslationBundle { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
-dontwarn javax.management.**
-dontwarn java.lang.management.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.login.**
-dontwarn javax.security.auth.callback.**
-dontwarn org.bouncycastle.**
-dontwarn org.apache.sshd.sftp.**
-dontwarn sun.security.x509.X509Key
# JGit 7.8.1 skips ProcessHandle in GC.PidLock.getPID on Android.
-dontwarn java.lang.ProcessHandle
