package com.xayah.core.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import com.xayah.core.util.NotificationUtil
import com.xayah.core.util.withMainContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

abstract class AbstractProcessingServiceProxy {
    private val run = ProcessingRun()
    private var mBinder: IBinder? = null
    @Volatile private var mService: AbstractProcessingService? = null
    private var mConnection: ServiceConnection? = null
    abstract val context: Context
    abstract val intent: Intent

    private suspend fun bindService(): AbstractProcessingService = suspendCancellableCoroutine { continuation ->
        if (mService == null) {
            mConnection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    if (mConnection !== this) return
                    mBinder = service

                    mService = (mBinder as AbstractProcessingService.OperationLocalBinder).getService()
                    if (continuation.isActive) continuation.resume(mService!!)
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    if (mConnection !== this) return
                    mBinder = null
                    mService = null
                    mConnection = null
                    val msg = "Service disconnected."
                    if (continuation.isActive) continuation.resumeWithException(RemoteException(msg))
                }

                override fun onBindingDied(name: ComponentName) {
                    if (mConnection !== this) return
                    mBinder = null
                    mService = null
                    mConnection = null
                    val msg = "Binding died."
                    if (continuation.isActive) continuation.resumeWithException(RemoteException(msg))
                }

                override fun onNullBinding(name: ComponentName) {
                    if (mConnection !== this) return
                    mBinder = null
                    mService = null
                    mConnection = null
                    val msg = "Null binding."
                    if (continuation.isActive) continuation.resumeWithException(RemoteException(msg))
                }
            }
            if (!context.bindService(intent, mConnection!!, Context.BIND_AUTO_CREATE)) {
                mConnection = null
                continuation.resumeWithException(RemoteException("Unable to bind processing service."))
            }
        } else {
            continuation.resume(checkNotNull(mService))
        }
    }

    /**
     * Destroy the service.
     */
    private fun unbind() {
        if (mConnection != null)
            context.unbindService(mConnection!!)
        mService?.stopSelf()
        mBinder = null
        mService = null
        mConnection = null
    }

    private suspend fun getService(): AbstractProcessingService = withMainContext {
        if (mService == null) {
            bindService()
        } else if (mBinder!!.isBinderAlive.not()) {
            unbind()
            bindService()
        } else {
            mService!!
        }
    }

    private suspend fun <T> runPhase(block: suspend AbstractProcessingService.() -> T): T {
        var service = mService
        try {
            return getService().also { service = it }.block()
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { service?.abortProcessing() }.onFailure { failure.addSuppressed(it) }
            }
            throw failure
        }
    }

    suspend fun initialize() = run.execute(initialize = true) { runPhase { initialize() } }

    suspend fun process() = run.execute {
        try {
            runPhase {
                initialize()
                preprocessing()
                processing()
                postProcessing()
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { unbind() }
        }
    }

    suspend fun destroyService() = run.stop {
        withMainContext {
            unbind()
            NotificationUtil.cancel(context)
        }
    }
}
