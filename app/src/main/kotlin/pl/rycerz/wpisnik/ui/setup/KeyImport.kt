package pl.rycerz.wpisnik.ui.setup

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.rycerz.wpisnik.core.git.SshKeys

/** Only public values may be observed by the screen. Each picker and confirmation belongs to one request. */
sealed interface KeyPrompt {
    data object Source : KeyPrompt
    class Picker : KeyPrompt
    class Paste(val filled: Boolean) : KeyPrompt
    class Reading : KeyPrompt
    class Unlock(val wrong: Boolean) : KeyPrompt
    class Confirm(val fingerprint: String) : KeyPrompt
    data object Failed : KeyPrompt
    data object TooLarge : KeyPrompt
}

private const val KEY_LIMIT = 64 * 1024

/** The setup entry owns the selected key. Changing the address releases it along with any unfinished import. */
internal class KeyImport(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val show: (KeyPrompt?) -> Unit,
    private val selected: (String) -> Unit,
) {
    private var step: KeyPrompt? = null
    private var input: ByteArray? = null
    private var pending: SshKeys.Imported.Ok? = null
    private var chosen: SshKeys.Imported.Ok? = null
    val hasKey: Boolean get() = chosen != null

    private fun move(next: KeyPrompt?) {
        step = next
        show(next)
    }

    fun begin() {
        if (step == null) move(KeyPrompt.Source)
    }

    fun chooseFile(): KeyPrompt.Picker? {
        if (step != KeyPrompt.Source) return null
        return KeyPrompt.Picker().also(::move)
    }

    fun file(request: KeyPrompt.Picker, open: (() -> InputStream?)?) {
        if (step !== request) return
        if (open == null) dismiss() else read(open = open)
    }

    fun choosePaste() {
        if (step == KeyPrompt.Source) move(KeyPrompt.Paste(false))
    }

    /** Called only by an explicit Paste action. Reject excess UTF-8 bytes before passing any to the parser. */
    fun paste(text: CharSequence?) {
        if (step !is KeyPrompt.Paste) return
        input?.fill(0)
        input = null
        if (text.isNullOrEmpty()) return move(KeyPrompt.Failed)
        if (text.length > KEY_LIMIT) return move(KeyPrompt.TooLarge)
        val buffer = ByteBuffer.allocate(KEY_LIMIT)
        try {
            val result = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text), buffer, true)
            if (result.isOverflow) return move(KeyPrompt.TooLarge)
            if (result.isError) return move(KeyPrompt.Failed)
            input = buffer.array().copyOf(buffer.position())
            move(KeyPrompt.Paste(true))
        } finally {
            buffer.array().fill(0)
        }
    }

    fun readPaste() {
        if (step is KeyPrompt.Paste && input != null) read()
    }

    fun unlock(passphrase: CharArray) {
        if (step !is KeyPrompt.Unlock) passphrase.fill('\u0000') else read(passphrase = passphrase)
    }

    private fun read(open: (() -> InputStream?)? = null, passphrase: CharArray? = null) {
        val request = KeyPrompt.Reading()
        var bytes = input
        input = null
        move(request)
        // Take ownership before dispatch. A late parser result must be erased even after cancellation.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var key: SshKeys.Imported.Ok? = null
            try {
                val next = withContext(io) {
                    if (open != null) {
                        val buffer = ByteArray(KEY_LIMIT + 1)
                        try {
                            var used = 0
                            open()?.use { stream ->
                                while (used < buffer.size) {
                                    val count = stream.read(buffer, used, buffer.size - used)
                                    if (count < 0) break
                                    if (count == 0) return@withContext KeyPrompt.Failed
                                    used += count
                                }
                            } ?: return@withContext KeyPrompt.Failed
                            if (used > KEY_LIMIT) return@withContext KeyPrompt.TooLarge
                            bytes = buffer.copyOf(used)
                        } finally {
                            buffer.fill(0)
                        }
                    }
                    when (val result = SshKeys.import(checkNotNull(bytes), passphrase)) {
                        is SshKeys.Imported.Ok -> {
                            key = result
                            KeyPrompt.Confirm(SshKeys.fingerprint(result.publicLine))
                        }
                        SshKeys.Imported.NeedsPassphrase -> KeyPrompt.Unlock(false)
                        SshKeys.Imported.WrongPassphrase -> KeyPrompt.Unlock(true)
                        SshKeys.Imported.Unsupported -> KeyPrompt.Failed
                    }
                }
                if (step !== request) return@launch
                if (next is KeyPrompt.Unlock) {
                    input = bytes
                    bytes = null
                } else if (next is KeyPrompt.Confirm) {
                    pending = key
                    key = null
                }
                move(next)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (step === request) move(KeyPrompt.Failed)
            } finally {
                key?.privateKey?.fill(0)
                bytes?.fill(0)
                passphrase?.fill('\u0000')
            }
        }
    }

    fun confirm(shown: KeyPrompt.Confirm) {
        if (step !== shown) return
        val candidate = pending ?: return
        chosen?.privateKey?.fill(0)
        chosen = candidate
        pending = null
        move(null)
        selected(candidate.publicLine)
    }

    /** A separate repository gets a temporary key. Only Done can keep it on this phone. */
    suspend fun generate() {
        var key: SshKeys.Generated? = null
        try {
            withContext(io) { key = SshKeys.generateEd25519("wpisnik") }
            val fresh = checkNotNull(key)
            chosen?.privateKey?.fill(0)
            chosen = SshKeys.Imported.Ok(fresh.privateKey, fresh.publicLine)
            key = null
            selected(fresh.publicLine)
        } finally {
            key?.privateKey?.fill(0)
        }
    }

    fun copyKey(): ByteArray? = chosen?.privateKey?.copyOf()

    fun dismiss() {
        pending?.privateKey?.fill(0)
        pending = null
        input?.fill(0)
        input = null
        move(null)
    }

    fun clear() {
        dismiss()
        chosen?.privateKey?.fill(0)
        chosen = null
    }
}
