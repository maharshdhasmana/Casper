package com.bikehack.nativebridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import java.util.LinkedList
import java.util.Locale
import java.util.UUID

@SuppressLint("MissingPermission")
class BleGattClient(
  private val context: Context,
  private val mainHandler: Handler,
  private val onLog: (String) -> Unit,
  private val onStateChanged: (String) -> Unit,
  private val onDeviceFound: (address: String, name: String) -> Unit,
  private val onReady: () -> Unit,
  private val onControlBytes: (ByteArray) -> Unit,
) {
  private data class PendingGattOp(
    val characteristic: BluetoothGattCharacteristic,
    val packet: ByteArray? = null,
    val retries: Int = 0,
  ) {
    val isWrite: Boolean = packet != null
  }

  private val bluetooth: BluetoothManager by lazy {
    context.getSystemService(BluetoothManager::class.java)
  }

  private var gatt: BluetoothGatt? = null
  private var phoneStatusChar: BluetoothGattCharacteristic? = null
  private var tbtChar: BluetoothGattCharacteristic? = null
  private var alertChar: BluetoothGattCharacteristic? = null
  private var missedCallChar: BluetoothGattCharacteristic? = null
  private var mediaChar: BluetoothGattCharacteristic? = null
  private var controlChar: BluetoothGattCharacteristic? = null

  private var gattBusy = false
  private var activeGattOp: PendingGattOp? = null
  private var gattFailureWindowStartedAt = 0L
  private val gattQueue = LinkedList<PendingGattOp>()

  var connectedAddress: String = ""
    private set
  var shouldReconnect: Boolean = false
    private set
  private var reconnectAttempts = 0
  var currentState: String = "SERVICE RUNNING"
    private set

  private val scanner
    get() = bluetooth.adapter?.bluetoothLeScanner

  val isConnected: Boolean
    get() = gatt != null

  val isBluetoothEnabled: Boolean
    get() = bluetooth.adapter?.isEnabled == true

  val isQueueEmpty: Boolean
    get() = gattQueue.isEmpty()

  private val scanCallback = object : ScanCallback() {
    override fun onScanResult(callbackType: Int, result: ScanResult) {
      val device = result.device ?: return
      if (!hasConnectPermission()) return
      val name = device.name ?: result.scanRecord?.deviceName ?: return
      onDeviceFound(device.address, name)
    }
  }

  private val gattCallback = object : BluetoothGattCallback() {
    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
      if (gatt !== this@BleGattClient.gatt) {
        onLog("IGNORING STALE GATT $status/$newState")
        return
      }
      if (newState == BluetoothProfile.STATE_CONNECTED) {
        onLog("CONNECTED")
        reconnectAttempts = 0
        emitState("CONNECTED")
        if (hasConnectPermission()) {
          gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
          gatt.discoverServices()
        }
      } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
        onLog("DISCONNECTED $status")
        emitState("DISCONNECTED")
        refreshGattCache(gatt)
        clearGatt()
        scheduleReconnect()
      }
    }

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
      if (gatt !== this@BleGattClient.gatt) return
      if (status != BluetoothGatt.GATT_SUCCESS) {
        onLog("MTU ERROR $status")
        if (hasConnectPermission()) gatt.disconnect()
        return
      }
      onLog("MTU $mtu")
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
      if (gatt !== this@BleGattClient.gatt) return
      if (status != BluetoothGatt.GATT_SUCCESS) {
        onLog("SERVICE ERROR $status")
        if (hasConnectPermission()) gatt.disconnect()
        return
      }
      mapCharacteristics(gatt.services)
      if (hasConnectPermission()) {
        gatt.requestMtu(517)
      }
      onLog("READY")
      onReady()
    }

    override fun onCharacteristicWrite(
      gatt: BluetoothGatt,
      characteristic: BluetoothGattCharacteristic,
      status: Int,
    ) {
      if (gatt !== this@BleGattClient.gatt) return
      gattBusy = false
      if (status != BluetoothGatt.GATT_SUCCESS) {
        handleGattFailure(status)
        return
      }
      activeGattOp = null
      gattFailureWindowStartedAt = 0L
      drainGattQueue()
    }

    @Deprecated("Deprecated in Java")
    override fun onCharacteristicRead(
      gatt: BluetoothGatt,
      characteristic: BluetoothGattCharacteristic,
      status: Int,
    ) {
      if (gatt !== this@BleGattClient.gatt) return
      gattBusy = false
      if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == CONTROL_UUID) {
        @Suppress("DEPRECATION")
        onControlBytes(characteristic.value ?: ByteArray(0))
      } else if (status != BluetoothGatt.GATT_SUCCESS) {
        handleGattFailure(status)
        return
      }
      activeGattOp = null
      gattFailureWindowStartedAt = 0L
      drainGattQueue()
    }

    override fun onCharacteristicRead(
      gatt: BluetoothGatt,
      characteristic: BluetoothGattCharacteristic,
      value: ByteArray,
      status: Int,
    ) {
      if (gatt !== this@BleGattClient.gatt) return
      gattBusy = false
      if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == CONTROL_UUID) {
        onControlBytes(value)
      } else if (status != BluetoothGatt.GATT_SUCCESS) {
        handleGattFailure(status)
        return
      }
      activeGattOp = null
      gattFailureWindowStartedAt = 0L
      drainGattQueue()
    }
  }

  fun startScan() {
    if (!hasScanPermission()) {
      onLog("SCAN PERMISSION MISSING")
      return
    }
    val adapter = bluetooth.adapter
    if (adapter == null || !adapter.isEnabled) {
      onLog("BLUETOOTH OFF")
      emitState("BLUETOOTH OFF")
      return
    }
    val bleScanner = scanner
    if (bleScanner == null) {
      onLog("BLE SCANNER UNAVAILABLE")
      emitState("BLUETOOTH OFF")
      return
    }
    bleScanner.stopScan(scanCallback)
    bleScanner.startScan(scanCallback)
    emitState("SCANNING")
    onLog("SCANNING")
    mainHandler.postDelayed({
      if (hasScanPermission() && bluetooth.adapter?.isEnabled == true) {
        scanner?.stopScan(scanCallback)
      }
      if (currentState == "SCANNING") {
        val nextState = when {
          gatt != null -> "CONNECTED"
          bluetooth.adapter?.isEnabled != true -> "BLUETOOTH OFF"
          else -> "SERVICE RUNNING"
        }
        emitState(nextState)
      }
    }, 10_000L)
  }

  fun armAutoConnect(address: String, displayName: String) {
    if (address.isBlank() || !hasConnectPermission()) return
    connectedAddress = address
    shouldReconnect = true
    onLog("REGISTERED BIKE READY ${displayName.take(24)}")
    mainHandler.postDelayed({
      if (gatt == null && connectedAddress == address && shouldReconnect) {
        connect(address = address, resetReconnectAttempts = false, autoConnect = true)
      }
    }, 750L)
  }

  fun connect(
    address: String,
    resetReconnectAttempts: Boolean = true,
    autoConnect: Boolean = false,
  ) {
    if (address.isBlank() || !hasConnectPermission()) {
      onLog("CONNECT PERMISSION/ADDRESS MISSING")
      return
    }
    clearGatt()
    connectedAddress = address
    shouldReconnect = true
    if (resetReconnectAttempts) {
      reconnectAttempts = 0
    }
    val adapter = bluetooth.adapter
    if (adapter == null || !adapter.isEnabled) {
      onLog("BLUETOOTH OFF")
      emitState("BLUETOOTH OFF")
      return
    }
    if (hasScanPermission()) {
      scanner?.stopScan(scanCallback)
    }
    val device = adapter.getRemoteDevice(address)
    emitState("CONNECTING")
    onLog(if (autoConnect) "AUTO CONNECTING $address" else "CONNECTING $address")
    gatt = try {
      device.connectGatt(context, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
    } catch (error: Exception) {
      onLog("CONNECT TRANSPORT RETRY ${error.message}")
      device.connectGatt(context, autoConnect, gattCallback)
    }
    if (gatt == null) {
      onLog("CONNECT FAILED")
      emitState("DISCONNECTED")
      scheduleReconnect()
    }
  }

  fun disconnect(keepRegistered: Boolean = false) {
    mainHandler.removeCallbacksAndMessages(RECONNECT_TOKEN)
    shouldReconnect = false
    if (!keepRegistered) {
      connectedAddress = ""
    }
    if (hasConnectPermission()) {
      gatt?.disconnect()
      gatt?.close()
    }
    clearGatt()
    emitState("DISCONNECTED")
  }

  fun onBluetoothStateChanged(state: Int, savedAddress: String) {
    when (state) {
      BluetoothAdapter.STATE_ON -> {
        val target = connectedAddress.ifBlank { savedAddress }
        if (target.isNotBlank() && shouldReconnect && gatt == null && hasConnectPermission()) {
          mainHandler.removeCallbacksAndMessages(RECONNECT_TOKEN)
          reconnectAttempts = 0
          onLog("BLUETOOTH ON")
          connect(target, resetReconnectAttempts = true, autoConnect = true)
        } else if (currentState == "BLUETOOTH OFF") {
          onLog("BLUETOOTH ON")
          emitState("SERVICE RUNNING")
        }
      }
      BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
        mainHandler.removeCallbacksAndMessages(RECONNECT_TOKEN)
        clearGatt()
        if (currentState != "BLUETOOTH OFF") {
          onLog("BLUETOOTH OFF")
          emitState("BLUETOOTH OFF")
        }
      }
    }
  }

  fun isHeadsetProfileConnected(): Boolean {
    if (!hasConnectPermission()) return false
    val adapter = bluetooth.adapter ?: return false
    return adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothAdapter.STATE_CONNECTED ||
      adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothAdapter.STATE_CONNECTED
  }

  fun writePhoneStatus(packet: ByteArray) = enqueue(phoneStatusChar, packet)

  fun writeMusic(packet: ByteArray) = enqueue(mediaChar, packet)

  fun writeNavigation(packet: ByteArray) = enqueue(tbtChar, packet, highPriority = true)

  fun writeAlert(packet: ByteArray) = enqueue(alertChar, packet, highPriority = true)

  fun writeMissedCall(packet: ByteArray) = enqueue(missedCallChar, packet, highPriority = true)

  fun pollControls() {
    val characteristic = controlChar ?: return
    if (gatt == null || gattQueue.isNotEmpty() || !hasConnectPermission()) return
    if (gattQueue.any { !it.isWrite && it.characteristic.uuid == characteristic.uuid }) return
    gattQueue.addLast(PendingGattOp(characteristic))
    drainGattQueue()
  }

  fun hasScanPermission(): Boolean =
    Build.VERSION.SDK_INT < 31 ||
      context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED

  fun hasConnectPermission(): Boolean =
    Build.VERSION.SDK_INT < 31 ||
      context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

  private fun emitState(state: String) {
    currentState = state
    onStateChanged(state)
  }

  private fun scheduleReconnect() {
    if (!shouldReconnect || connectedAddress.isBlank() || !hasConnectPermission()) return
    if (bluetooth.adapter?.isEnabled != true) {
      emitState("BLUETOOTH OFF")
      return
    }
    val delay = (2500L shl reconnectAttempts.coerceAtMost(3)).coerceAtMost(30_000L)
    reconnectAttempts += 1
    mainHandler.removeCallbacksAndMessages(RECONNECT_TOKEN)
    mainHandler.postDelayed({
      if (gatt == null && shouldReconnect && connectedAddress.isNotBlank()) {
        onLog("RECONNECTING $reconnectAttempts")
        connect(
          connectedAddress,
          resetReconnectAttempts = false,
          autoConnect = true,
        )
      }
    }, RECONNECT_TOKEN, delay)
  }

  private fun clearGatt() {
    phoneStatusChar = null
    tbtChar = null
    alertChar = null
    missedCallChar = null
    mediaChar = null
    controlChar = null
    gattQueue.clear()
    gattBusy = false
    activeGattOp = null
    gattFailureWindowStartedAt = 0L
    if (hasConnectPermission()) {
      gatt?.close()
    }
    gatt = null
  }

  private fun mapCharacteristics(services: List<BluetoothGattService>) {
    services.flatMap { it.characteristics }.forEach { characteristic ->
      when (characteristic.uuid.toString().lowercase(Locale.US)) {
        BleIds.PHONE_STATUS -> phoneStatusChar = characteristic
        BleIds.TBT_INFO -> tbtChar = characteristic
        BleIds.ALERTS -> alertChar = characteristic
        BleIds.MISSED_CALL -> missedCallChar = characteristic
        BleIds.MEDIA_INFO -> mediaChar = characteristic
        BleIds.CONTROL -> controlChar = characteristic
      }
    }
  }

  private fun enqueue(
    characteristic: BluetoothGattCharacteristic?,
    packet: ByteArray,
    highPriority: Boolean = false,
  ) {
    if (characteristic == null || gatt == null) return
    val charUuid = characteristic.uuid
    val singleSlot = charUuid == TBT_UUID || charUuid == PHONE_STATUS_UUID || charUuid == MEDIA_UUID
    if (singleSlot) {
      gattQueue.removeAll { it.isWrite && it.characteristic.uuid == charUuid }
    }
    while (gattQueue.size >= MAX_GATT_QUEUE) {
      gattQueue.pollLast()
    }
    val op = PendingGattOp(characteristic, packet)
    if (highPriority) {
      gattQueue.addFirst(op)
    } else {
      gattQueue.addLast(op)
    }
    drainGattQueue()
  }

  private fun drainGattQueue() {
    val currentGatt = gatt ?: return
    if (gattBusy || gattQueue.isEmpty() || !hasConnectPermission()) return
    val pending = gattQueue.removeFirst()
    activeGattOp = pending
    gattBusy = true
    try {
      val status = if (pending.isWrite) {
        val packet = pending.packet ?: ByteArray(0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          currentGatt.writeCharacteristic(
            pending.characteristic,
            packet,
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
          )
        } else {
          @Suppress("DEPRECATION")
          pending.characteristic.value = packet
          pending.characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
          @Suppress("DEPRECATION")
          if (currentGatt.writeCharacteristic(pending.characteristic)) {
            BluetoothGatt.GATT_SUCCESS
          } else {
            GATT_STATUS_SUBMIT_FAILED
          }
        }
      } else {
        @Suppress("DEPRECATION")
        if (currentGatt.readCharacteristic(pending.characteristic)) {
          BluetoothGatt.GATT_SUCCESS
        } else {
          GATT_STATUS_SUBMIT_FAILED
        }
      }
      if (status != BluetoothGatt.GATT_SUCCESS) {
        gattBusy = false
        handleGattFailure(status)
      }
    } catch (error: Exception) {
      gattBusy = false
      handleGattFailure(GATT_STATUS_SUBMIT_FAILED, error.message)
    }
  }

  private fun handleGattFailure(status: Int, message: String? = null) {
    val pending = activeGattOp
    val now = SystemClock.elapsedRealtime()
    if (gattFailureWindowStartedAt == 0L) {
      gattFailureWindowStartedAt = now
    }
    val transient = status == GATT_STATUS_SUBMIT_FAILED || status == 133 || status == 201
    if (
      transient &&
      pending != null &&
      pending.retries < 3 &&
      now - gattFailureWindowStartedAt < GATT_FAILURE_WINDOW_MS
    ) {
      activeGattOp = null
      val retried = pending.copy(retries = pending.retries + 1)
      onLog("GATT RETRY $status ${retried.retries}/3")
      mainHandler.postDelayed({
        if (gatt != null && hasConnectPermission()) {
          gattQueue.addLast(retried)
          drainGattQueue()
        }
      }, 250L)
      return
    }
    onLog("GATT FAILED $status ${message.orEmpty()}".trim())
    activeGattOp = null
    gattFailureWindowStartedAt = 0L
    if (hasConnectPermission()) {
      gatt?.disconnect()
    }
  }

  private fun refreshGattCache(target: BluetoothGatt) {
    try {
      target.javaClass.getMethod("refresh").invoke(target)
      onLog("GATT CACHE REFRESH")
    } catch (_: Exception) {
    }
  }

  companion object {
    private const val MAX_GATT_QUEUE = 20
    private const val GATT_STATUS_SUBMIT_FAILED = 201
    private const val GATT_FAILURE_WINDOW_MS = 10_000L
    private val RECONNECT_TOKEN = Any()
    private val TBT_UUID = UUID.fromString(BleIds.TBT_INFO)
    private val PHONE_STATUS_UUID = UUID.fromString(BleIds.PHONE_STATUS)
    private val MEDIA_UUID = UUID.fromString(BleIds.MEDIA_INFO)
    private val CONTROL_UUID = UUID.fromString(BleIds.CONTROL)
  }
}
