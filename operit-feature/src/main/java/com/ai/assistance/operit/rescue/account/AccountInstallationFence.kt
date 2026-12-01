package com.ai.assistance.operit.rescue.account

import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

/** Cross-process revocation marker outside snapshot data; contains no credentials. */
internal class AccountInstallationFence(private val file: File) {
    data class State(val epoch: String, val restoring: Boolean)

    fun <T> locked(action: (State, (State) -> Unit) -> T): T = synchronized(processLock) {
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
        RandomAccessFile(file, "rw").use { data ->
            data.channel.lock().use {
                fun persist(state: State) {
                    data.seek(0)
                    data.writeUTF(state.epoch)
                    data.writeBoolean(state.restoring)
                    data.setLength(data.filePointer)
                    data.fd.sync()
                }
                val state = if (data.length() == 0L) {
                    State(UUID.randomUUID().toString(), false).also(::persist)
                } else {
                    data.seek(0)
                    State(data.readUTF(), data.readBoolean())
                }
                action(state, ::persist)
            }
        }
    }

    fun beginRestore() = locked { _, save -> save(State(UUID.randomUUID().toString(), true)) }
    fun endRestore() = locked { state, save -> save(state.copy(restoring = false)) }

    private companion object {
        val processLock = Any()
    }
}
