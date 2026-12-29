package dev.snapmaker.reloaded.touchscreen.jobs

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Screen lifetime owns a binding; the started service retains an explicitly opened print session. */
class MachinePrintViewModel(application: Application) : AndroidViewModel(application) {
    private val mutableService = MutableStateFlow<MachinePrintService?>(null)
    val service = mutableService.asStateFlow()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            mutableService.value = (binder as MachinePrintService.LocalBinder).service
        }
        override fun onServiceDisconnected(name: ComponentName) { mutableService.value = null }
        override fun onBindingDied(name: ComponentName) { mutableService.value = null }
        override fun onNullBinding(name: ComponentName) { mutableService.value = null }
    }
    private val bound = application.bindService(Intent(application, MachinePrintService::class.java),
        connection, Context.BIND_AUTO_CREATE)

    override fun onCleared() {
        if (bound) getApplication<Application>().unbindService(connection)
    }
}
