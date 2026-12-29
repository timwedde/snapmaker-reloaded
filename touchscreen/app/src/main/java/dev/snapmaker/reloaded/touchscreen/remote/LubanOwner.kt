package dev.snapmaker.reloaded.touchscreen.remote

import android.content.Context
import android.net.wifi.WifiManager
import dev.snapmaker.reloaded.remote.*
import dev.snapmaker.reloaded.protocol.ProductInfo
import dev.snapmaker.reloaded.protocol.ReadOnlyCommands
import dev.snapmaker.reloaded.touchscreen.ArtisanApplication
import dev.snapmaker.reloaded.touchscreen.jobs.PrintOwner
import dev.snapmaker.reloaded.touchscreen.settings.MachineName
import java.net.InetSocketAddress
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** The existing print service owns both TCP and UART; losing a client never closes the print. */
class LubanOwner(context: Context, private val scope: CoroutineScope, private val print: PrintOwner,
    private val headId: () -> Int,
    private val prepareConnection: suspend () -> Unit = {}) {
    private val appContext = context.applicationContext
    private val wifi = appContext.getSystemService(WifiManager::class.java)
    private val files = RemotePrintFiles(context.filesDir.toPath().resolve("jobs"))
    internal val backend = RetainedRemotePrint(print, files, headId)
    val server = RemoteServerOwner(context, scope, InetSocketAddress("0.0.0.0", RemoteWire.TCP_PORT), {}) { job ->
        scope.launch(Dispatchers.Main.immediate) {
            android.widget.Toast.makeText(appContext, appContext.getString(
                dev.snapmaker.reloaded.touchscreen.R.string.remote_received, job.identity.fileName), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
    private var operation: Job? = null
    private val mutableProduct = MutableStateFlow<ProductInfo?>(null)
    val product = mutableProduct.asStateFlow()
    init {
        scope.launch {
            print.state.map { it.connected }.distinctUntilChanged().collect { if (!it) mutableProduct.value = null }
        }
    }

    /** Bind only after the appliance has handed over from stock. Safe to call again. */
    fun start() {
        if (server.state.value.address != null) return
        act {
            server.start(controller = {
                headId()
                prepareConnection()
                withContext(Dispatchers.Main.immediate) {
                    (appContext as ArtisanApplication).closeDiagnostics?.invoke()
                }
                print.connectAndAwait().also { controller ->
                    mutableProduct.value = controller.query(ReadOnlyCommands.productInfo())
                }
            }, print = backend, orcaPort = 8080,
                laser = RetainedRemoteLaser(appContext, print, server.approvals, headId),
                discoveryBind = InetSocketAddress("0.0.0.0", RemoteWire.DISCOVERY_PORT), advertisement = {
                    @Suppress("DEPRECATION")
                    val address = wifi.connectionInfo.ipAddress
                    RemoteAdvertisement(MachineName.read(appContext),
                        (0..3).joinToString(".") { ((address ushr (8 * it)) and 255).toString() })
                })
        }
    }

    fun configure(settings: RemoteSettings) = act { server.configure(settings) }
    fun disconnect() = act { server.disconnectClient() }

    private fun act(block: suspend () -> Unit) {
        if (operation?.isActive == true) return
        mutableBusy.value = true
        mutableError.value = null
        operation = scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { mutableError.value = failure.message ?: "Luban connection failed" }
            finally { mutableBusy.value = false }
        }
    }
}
