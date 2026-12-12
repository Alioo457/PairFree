package io.github.omegadestroyer.pairfree.bluetooth

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finds the Bluetooth LE side of dual-mode earbuds when it does not answer on the classic address:
 * checks connected GATT devices, scans for the device with that address itself or a unique advertised
 * name/service match, and falls back to a matching bonded LE twin. It needs BLUETOOTH_SCAN, which
 * PairFree asks for only when the user opens such a model, and is never used for location.
 */
class SkullcandyFinder(
    private val adapter: BluetoothAdapter,
    private val log: ((String) -> Unit)? = null,
    private val context: Context? = null,
) {
    private fun String.cleanName(): String? = trim { it <= ' ' }.takeIf { it.isNotEmpty() }

    private fun matchesName(candidate: String?, names: List<String>): Boolean {
        val clean = candidate?.cleanName() ?: return false
        return names.any { it.equals(clean, ignoreCase = true) }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun connectedLe(names: List<String>, address: String): BluetoothDevice? {
        val manager = context?.getSystemService(BluetoothManager::class.java) ?: return null
        val devices = try {
            manager.getConnectedDevices(BluetoothProfile.GATT)
        } catch (_: SecurityException) {
            return null
        }
        return devices.filter { d ->
            !d.address.equals(address, ignoreCase = true) &&
                matchesName(try { d.name } catch (_: SecurityException) { null }, names)
        }.singleOrNull()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun bondedTwin(names: List<String>, address: String): BluetoothDevice? {
        val devices = try {
            adapter.bondedDevices.orEmpty()
        } catch (_: SecurityException) {
            return null
        }
        return devices.filter { d ->
            !d.address.equals(address, ignoreCase = true) &&
                d.type == BluetoothDevice.DEVICE_TYPE_LE &&
                matchesName(try { d.name } catch (_: SecurityException) { null }, names)
        }.singleOrNull()
    }

    @RequiresPermission(allOf = [Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT])
    suspend fun find(names: List<String>, address: String, services: List<String> = emptyList()): BluetoothDevice? {
        connectedLe(names, address)?.let {
            log?.invoke("found connected LE device")
            return it
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            log?.invoke("scan unavailable: no LE scanner")
            return bondedTwin(names, address)?.also { log?.invoke("found bonded LE twin") }
        }
        val sure = CompletableDeferred<BluetoothDevice?>()
        val byName = mutableMapOf<String, BluetoothDevice>()
        val byService = mutableMapOf<String, BluetoothDevice>()
        val serviceSet = services.map { it.lowercase() }.toSet()
        val seen = AtomicInteger(0)
        val callback = object : ScanCallback() {
            @Suppress("MissingPermission")
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                seen.incrementAndGet()
                val found = result.device
                if (found.address.equals(address, ignoreCase = true)) {
                    sure.complete(found)
                    return
                }
                val recordName = result.scanRecord?.deviceName
                val deviceName = try { found.name } catch (_: SecurityException) { null }
                if (matchesName(recordName, names) || matchesName(deviceName, names)) {
                    synchronized(byName) { byName[found.address] = found }
                }
                if (serviceSet.isNotEmpty() && result.scanRecord?.serviceUuids?.any { it.uuid.toString().lowercase() in serviceSet } == true) {
                    synchronized(byService) { byService[found.address] = found }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                log?.invoke("scan failed: $errorCode")
                sure.complete(null)
            }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        val exact = try {
            // The same address for certain; else the one device of the model's name or service, never a guess between several.
            withTimeoutOrNull(SCAN_MS) { sure.await() }
        } finally {
            try {
                scanner.stopScan(callback)
            } catch (_: IllegalStateException) {
                // Bluetooth went off meanwhile.
            }
        }
        val nameCandidates = synchronized(byName) { byName.values.toList() }
        val serviceCandidates = synchronized(byService) { byService.values.toList() }
        val picked = exact
            ?: nameCandidates.singleOrNull()
            ?: serviceCandidates.singleOrNull()
            ?: bondedTwin(names, address)?.also { log?.invoke("found bonded LE twin") }
        log?.invoke("scan saw ${seen.get()} adverts (${nameCandidates.size} name, ${serviceCandidates.size} service); found ${if (picked == null) "nothing" else "the product"}")
        return picked
    }

    companion object {
        const val SCAN_MS = 10_000L
    }
}
