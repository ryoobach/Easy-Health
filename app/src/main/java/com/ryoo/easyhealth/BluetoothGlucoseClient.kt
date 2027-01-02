package com.ryoo.easyhealth

// Easy Health 1.95: indication-aware blood pressure, weight parsing, and serialized GATT diagnostics.

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.UUID

data class MeterCandidate(val name: String, val address: String, val device: BluetoothDevice)

data class MeterReading(val type: String, val value: String, val timestamp: Long, val sequence: Int)

class BluetoothGlucoseClient(private val context: Context) {
    interface Listener {
        fun onStatus(message: String)
        fun onDevices(devices: List<MeterCandidate>)
        fun onConnected(device: MeterCandidate)
        fun onReadings(readings: List<MeterReading>)
        fun onError(message: String)
    }

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val handler = Handler(Looper.getMainLooper())
    private val found = linkedMapOf<String, MeterCandidate>()
    private var scanCallback: ScanCallback? = null
    private var gatt: BluetoothGatt? = null
    private var listener: Listener? = null
    private var activeDevice: MeterCandidate? = null
    private val pending = mutableListOf<MeterReading>()
    private val ketoneSequences = mutableSetOf<Int>()
    private val descriptorQueue = java.util.ArrayDeque<BluetoothGattDescriptor>()
    private var descriptorWriting = false
    private var measurementReady = false
    private var contextReady = false
    private var racpReady = false
    private var requestedRecords = false
    private var timeSyncPending = false

    companion object {
        private val OMRON_SERVICE = UUID.fromString("0000fe4a-0000-1000-8000-00805f9b34fb")
        private val BLOOD_PRESSURE_SERVICE = UUID.fromString("00001810-0000-1000-8000-00805f9b34fb")
        private val BLOOD_PRESSURE_MEASUREMENT = UUID.fromString("00002a35-0000-1000-8000-00805f9b34fb")
        private val GLUCOSE_SERVICE = UUID.fromString("00001808-0000-1000-8000-00805f9b34fb")
        private val WEIGHT_SCALE_SERVICE = UUID.fromString("0000181d-0000-1000-8000-00805f9b34fb")
        private val BODY_COMPOSITION_SERVICE = UUID.fromString("0000181b-0000-1000-8000-00805f9b34fb")
        private val WEIGHT_MEASUREMENT = UUID.fromString("00002a9d-0000-1000-8000-00805f9b34fb")
        private val BODY_COMPOSITION_MEASUREMENT = UUID.fromString("00002a9c-0000-1000-8000-00805f9b34fb")
        private val CURRENT_TIME_SERVICE = UUID.fromString("00001805-0000-1000-8000-00805f9b34fb")
        private val CURRENT_TIME = UUID.fromString("00002a2b-0000-1000-8000-00805f9b34fb")
        private val MEASUREMENT = UUID.fromString("00002a18-0000-1000-8000-00805f9b34fb")
        private val CONTEXT = UUID.fromString("00002a34-0000-1000-8000-00805f9b34fb")
        private val RACP = UUID.fromString("00002a52-0000-1000-8000-00805f9b34fb")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val CLIENT_CHARACTERISTIC_CONFIG = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val SCAN_MS = 15000L
    }

    fun startScan(listener: Listener) {
        this.listener = listener
        val a = adapter
        if (a == null || !a.isEnabled) {
            listener.onError("휴대폰 블루투스를 켜 주세요.")
            return
        }
        if (!hasPermission(Manifest.permission.BLUETOOTH_SCAN)) {
            listener.onError("주변 기기 검색 권한이 필요합니다.")
            return
        }
        stopScan()
        found.clear()
        listener.onDevices(emptyList())
        listener.onStatus("주변 측정기기를 찾고 있습니다. 측정기를 페어링 모드로 바꿔 주세요.")
        val scanner = a.bluetoothLeScanner
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val device = result.device ?: return
                val advertisedServices = result.scanRecord?.serviceUuids.orEmpty().map { it.uuid }
                val advertisedOmron = OMRON_SERVICE in advertisedServices
                val advertisedScale = WEIGHT_SCALE_SERVICE in advertisedServices || BODY_COMPOSITION_SERVICE in advertisedServices
                val rawName = result.scanRecord?.deviceName ?: safeName(device)
                val name = rawName?.takeIf { it.isNotBlank() }
                    ?: if (advertisedOmron) "OMRON HEM-7140T1"
                    else if (advertisedScale) "CAS BFA-S12"
                    else return
                val normalized = name.lowercase()
                val recognizedName = listOf("contour", "caresens", "i-sens", "glucose", "omron", "cas", "bfa", "scale", "weight", "body").any { normalized.contains(it) }
                if (!advertisedOmron && !advertisedScale && !recognizedName) return
                val candidate = MeterCandidate(name, device.address, device)
                found[device.address] = candidate
                handler.post { this@BluetoothGlucoseClient.listener?.onDevices(found.values.toList()) }
            }
            override fun onScanFailed(errorCode: Int) {
                handler.post { this@BluetoothGlucoseClient.listener?.onError("블루투스 검색에 실패했습니다. ($errorCode)") }
            }
        }
        scanCallback = callback
        try {
            scanner.startScan(callback)
            handler.postDelayed({
                stopScan()
                this.listener?.onStatus(if (found.isEmpty()) "측정기기를 찾지 못했습니다. 측정기 페어링 모드와 휴대폰 권한을 확인해 주세요." else "검색이 끝났습니다. 연결할 측정기를 선택해 주세요.")
                this.listener?.onDevices(found.values.toList())
            }, SCAN_MS)
        } catch (_: SecurityException) {
            listener.onError("블루투스 검색 권한을 허용해 주세요.")
        } catch (e: Exception) {
            listener.onError("검색을 시작하지 못했습니다: ${e.localizedMessage ?: "오류"}")
        }
    }

    fun stopScan() {
        val callback = scanCallback ?: return
        try {
            if (hasPermission(Manifest.permission.BLUETOOTH_SCAN)) adapter?.bluetoothLeScanner?.stopScan(callback)
        } catch (_: Exception) { }
        scanCallback = null
    }

    fun connect(candidate: MeterCandidate, listener: Listener) {
        this.listener = listener
        stopScan()
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            listener.onError("블루투스 연결 권한이 필요합니다.")
            return
        }
        closeGatt()
        activeDevice = candidate
        pending.clear()
        ketoneSequences.clear()
        descriptorQueue.clear()
        descriptorWriting = false
        measurementReady = false
        contextReady = false
        racpReady = false
        requestedRecords = false
        timeSyncPending = false
        try {
            listener.onStatus("${candidate.name} 연결 중입니다.")
            if (candidate.device.bondState != BluetoothDevice.BOND_BONDED) {
                candidate.device.createBond()
            }
            gatt = if (Build.VERSION.SDK_INT >= 23) {
                candidate.device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } else {
                candidate.device.connectGatt(context, false, gattCallback)
            }
        } catch (e: Exception) {
            listener.onError("측정기 연결에 실패했습니다: ${e.localizedMessage ?: "오류"}")
        }
    }


    fun connectAddress(name: String, address: String, listener: Listener) {
        if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            listener.onError("블루투스 연결 권한이 필요합니다.")
            return
        }
        try {
            val device = adapter?.getRemoteDevice(address)
            if (device == null) {
                listener.onError("등록된 측정기를 찾을 수 없습니다.")
                return
            }
            connect(MeterCandidate(name, address, device), listener)
        } catch (e: Exception) {
            listener.onError("등록된 측정기에 연결하지 못했습니다: ${e.localizedMessage ?: "오류"}")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                handler.post { listener?.onError("측정기 연결이 끊겼습니다. ($status)") }
                closeGatt()
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                handler.post { listener?.onStatus("연결됨. 측정 기록 서비스를 확인하고 있습니다.") }
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                handler.post { listener?.onStatus("측정기 연결이 종료되었습니다.") }
                closeGatt()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                handler.post { listener?.onError("측정기 데이터 서비스를 찾지 못했습니다.") }
                return
            }
            EasyHealthDiagnostics.record("BLE GATT discovery complete: device=" + activeDevice?.name + ", address=" + activeDevice?.address + ", services=" + g.services.size + ", status=" + status)
            g.services.forEach { service ->
                EasyHealthDiagnostics.record("BLE service: " + service.uuid)
                service.characteristics.forEach { characteristic ->
                    val p = characteristic.properties
                    val flags = listOf("READ" to BluetoothGattCharacteristic.PROPERTY_READ, "WRITE" to BluetoothGattCharacteristic.PROPERTY_WRITE, "WRITE_NO_RESPONSE" to BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE, "NOTIFY" to BluetoothGattCharacteristic.PROPERTY_NOTIFY, "INDICATE" to BluetoothGattCharacteristic.PROPERTY_INDICATE).filter { (_, bit) -> (p and bit) != 0 }.joinToString { it.first }
                    EasyHealthDiagnostics.record("BLE characteristic: service=" + service.uuid + ", characteristic=" + characteristic.uuid + ", properties=" + flags + ", descriptors=" + characteristic.descriptors.joinToString { it.uuid.toString() })
                }
            }
            val bloodPressureService = g.getService(BLOOD_PRESSURE_SERVICE)
            val bloodPressureMeasurement = bloodPressureService?.getCharacteristic(BLOOD_PRESSURE_MEASUREMENT)
            if (bloodPressureMeasurement != null) {
                handler.post {
                    activeDevice?.let { listener?.onConnected(it) }
                    listener?.onStatus("표준 혈압 서비스(1810)를 확인했습니다. 혈압 측정값 수신을 기다립니다.")
                }
                enableNotifications(g, bloodPressureMeasurement)
                requestCurrentTimeSync(g)
                return
            }
            val omronService = g.getService(OMRON_SERVICE)
            if (omronService != null) {
                val profile = omronService.characteristics.joinToString { characteristic ->
                    val properties = mutableListOf<String>()
                    if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) properties.add("READ")
                    if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) properties.add("WRITE")
                    if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) properties.add("WRITE_NO_RESPONSE")
                    if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) properties.add("NOTIFY")
                    if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) properties.add("INDICATE")
                    "${characteristic.uuid}(${properties.joinToString(",")})"
                }
                handler.post {
                    activeDevice?.let { listener?.onConnected(it) }
                    listener?.onStatus("OMRON FE4A 전용 서비스 연결 확인. 특성 수신을 준비합니다. 기록 프로토콜은 실제 패킷 확인 후 적용합니다.")
                }
                omronService.characteristics.forEach { characteristic ->
                    enableSupportedUpdates(g, characteristic)
                    if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) readCharacteristic(g, characteristic)
                }
                requestCurrentTimeSync(g)
                return
            }
            val weightScaleService = g.getService(WEIGHT_SCALE_SERVICE)
            val bodyCompositionService = g.getService(BODY_COMPOSITION_SERVICE)
            if (weightScaleService != null || bodyCompositionService != null || activeDevice?.name?.let { name ->
                    val normalized = name.lowercase().replace(Regex("[^a-z0-9]"), "")
                    normalized.contains("bfa") || normalized.contains("cas") || normalized.contains("myscale") || normalized.contains("weightscale") || normalized == "scale"
                } == true) {
                handler.post {
                    activeDevice?.let { listener?.onConnected(it) }
                    val services = listOfNotNull(weightScaleService?.uuid, bodyCompositionService?.uuid).joinToString()
                    listener?.onStatus("체중계 GATT 확인. 측정 특성 구독 및 수신 대기 중입니다. 서비스: $services")
                }
                weightScaleService?.getCharacteristic(WEIGHT_MEASUREMENT)?.let { enableNotifications(g, it) }
                bodyCompositionService?.getCharacteristic(BODY_COMPOSITION_MEASUREMENT)?.let { enableNotifications(g, it) }
                // CAS 기기가 표준 181D/181B 이외의 특성을 제공하는 경우에도 실제 수신 패킷을 진단 로그에 남깁니다.
                val isCasScale = activeDevice?.name?.lowercase()?.let { it.contains("cas") || it.contains("bfa") || it.contains("scale") } == true
                val candidateServices = if (isCasScale) g.services else listOfNotNull(weightScaleService, bodyCompositionService)
                candidateServices.flatMap { it.characteristics }
                    .filter { it.uuid != WEIGHT_MEASUREMENT && it.uuid != BODY_COMPOSITION_MEASUREMENT }
                    .forEach { characteristic ->
                        enableSupportedUpdates(g, characteristic)
                        if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) readCharacteristic(g, characteristic)
                    }
                requestCurrentTimeSync(g)
                return
            }
            val service = g.getService(GLUCOSE_SERVICE)
            val measurement = service?.getCharacteristic(MEASUREMENT)
            val racp = service?.getCharacteristic(RACP)
            if (service == null || measurement == null || racp == null) {
                handler.post { listener?.onError("이 기기는 표준 혈당 기록 서비스(1808)를 제공하지 않습니다. 기기별 연결 방식을 추가로 확인해야 합니다.") }
                return
            }
            handler.post { activeDevice?.let { listener?.onConnected(it) } }
            enableNotifications(g, measurement)
            service.getCharacteristic(CONTEXT)?.let { enableNotifications(g, it) }
            enableNotifications(g, racp)
            handler.post { listener?.onStatus("측정 기록 수신을 준비하고 있습니다.") }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            EasyHealthDiagnostics.record("BLE CCCD write: characteristic=" + descriptor.characteristic.uuid + ", status=" + status)
            descriptorWriting = false
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val c = descriptor.characteristic
                if (c.uuid == MEASUREMENT) measurementReady = true
                if (c.uuid == CONTEXT) contextReady = true
                if (c.uuid == RACP) racpReady = true
            }
            writeNextDescriptor(g)
            runPendingTimeSync(g)
            if (status != BluetoothGatt.GATT_SUCCESS) return
            if (measurementReady && racpReady && (serviceHasContext(g).not() || contextReady) && !requestedRecords) {
                requestedRecords = true
                handler.post { listener?.onStatus("저장된 측정 기록을 요청했습니다.") }
                writeRacp(g, byteArrayOf(0x01, 0x01))
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            val value = characteristic.value ?: byteArrayOf()
            recordCharacteristicRead(characteristic, value, status)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            recordCharacteristicRead(characteristic, value, status)
        }

        private fun recordCharacteristicRead(characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            EasyHealthDiagnostics.record("BLE characteristic read: service=" + characteristic.service.uuid + ", characteristic=" + characteristic.uuid + ", status=" + status + ", length=" + value.size + ", hex=" + value.take(64).joinToString("") { "%02X".format(it) })
            if (status == BluetoothGatt.GATT_SUCCESS && characteristic.uuid == WEIGHT_MEASUREMENT) {
                parseWeightMeasurement(value)?.let { reading -> handler.post { listener?.onReadings(listOf(reading)); listener?.onStatus("체중 측정값을 읽었습니다.") } }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            EasyHealthDiagnostics.record("BLE characteristic write: service=" + characteristic.service.uuid + ", characteristic=" + characteristic.uuid + ", status=" + status)
        }

        @Deprecated("Use the API 33 value callback")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handleCharacteristicChanged(characteristic, characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleCharacteristicChanged(characteristic, value)
        }

        private fun handleCharacteristicChanged(characteristic: BluetoothGattCharacteristic, bytes: ByteArray) {
            EasyHealthDiagnostics.record("BLE packet received: service=" + characteristic.service.uuid + ", characteristic=" + characteristic.uuid + ", length=" + bytes.size + ", hex=" + bytes.take(64).joinToString("") { "%02X".format(it) })
            if (characteristic.uuid == WEIGHT_MEASUREMENT) {
                parseWeightMeasurement(bytes)?.let { reading -> handler.post { listener?.onReadings(listOf(reading)); listener?.onStatus("체중 측정값을 수신했습니다.") } }
            } else if (characteristic.uuid == BODY_COMPOSITION_MEASUREMENT) {
                EasyHealthDiagnostics.record("BLE body composition payload captured; raw=" + bytes.joinToString("") { "%02X".format(it) })
            } else if (characteristic.uuid == BLOOD_PRESSURE_MEASUREMENT) {
                parseBloodPressure(bytes)?.let { reading ->
                    handler.post {
                        listener?.onReadings(listOf(reading))
                        listener?.onStatus("혈압 측정값을 수신했습니다.")
                    }
                }
            } else if (characteristic.uuid == MEASUREMENT) parseMeasurement(bytes)?.let { reading ->
                synchronized(pending) {
                    pending.removeAll { it.sequence == reading.sequence }
                    pending.add(if (ketoneSequences.contains(reading.sequence)) reading.copy(type = "케톤", value = (reading.value.toDoubleOrNull()?.div(10.0)?.toString() ?: reading.value)) else reading)
                }
            } else if (characteristic.uuid == CONTEXT) {
                parseContext(bytes)?.let { contextInfo ->
                    synchronized(pending) {
                        if (contextInfo.second) {
                            ketoneSequences.add(contextInfo.first)
                            val index = pending.indexOfFirst { it.sequence == contextInfo.first }
                            if (index >= 0) pending[index] = pending[index].copy(type = "케톤", value = (pending[index].value.toDoubleOrNull()?.div(10.0)?.toString() ?: pending[index].value))
                        }
                    }
                }
            } else if (characteristic.uuid == RACP && bytes.size >= 2 && bytes[0].toInt() == 6) {
                val result = synchronized(pending) { pending.toList() }
                handler.post {
                    if (result.isEmpty()) listener?.onStatus("가져올 새 측정 기록이 없습니다.")
                    else listener?.onReadings(result)
                }
            }
        }
    }

    private fun enableNotifications(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        try {
            val properties = characteristic.properties
            val supportsIndication = (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
            val supportsNotification = (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
            if (!supportsIndication && !supportsNotification) {
                EasyHealthDiagnostics.record("BLE update unsupported: characteristic=" + characteristic.uuid + ", properties=" + properties)
                return
            }
            val localEnabled = g.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(CCCD)
            if (descriptor == null) {
                EasyHealthDiagnostics.record("BLE update unavailable: CCCD missing, characteristic=" + characteristic.uuid + ", localEnabled=" + localEnabled)
                return
            }
            val indication = supportsIndication && (!supportsNotification || characteristic.uuid == BLOOD_PRESSURE_MEASUREMENT || characteristic.uuid == RACP)
            val mode = if (indication) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            EasyHealthDiagnostics.record("BLE update requested: characteristic=" + characteristic.uuid + ", mode=" + (if (indication) "INDICATE" else "NOTIFY") + ", localEnabled=" + localEnabled)
            descriptor.value = mode
            synchronized(descriptorQueue) { descriptorQueue.add(descriptor) }
            writeNextDescriptor(g)
        } catch (e: Exception) {
            EasyHealthDiagnostics.record("BLE update setup failed: characteristic=" + characteristic.uuid + ", error=" + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun enableSupportedUpdates(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val p = characteristic.properties
        if ((p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0)
            enableNotifications(g, characteristic)
        else EasyHealthDiagnostics.record("BLE custom characteristic has no update property: " + characteristic.uuid + ", properties=" + p)
    }

    private fun readCharacteristic(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        try {
            val started = g.readCharacteristic(characteristic)
            EasyHealthDiagnostics.record("BLE characteristic read requested: " + characteristic.uuid + ", started=" + started)
        } catch (e: Exception) {
            EasyHealthDiagnostics.record("BLE characteristic read failed: " + characteristic.uuid + ", error=" + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun requestCurrentTimeSync(g: BluetoothGatt) {
        timeSyncPending = true
        runPendingTimeSync(g)
    }

    private fun runPendingTimeSync(g: BluetoothGatt) {
        if (!timeSyncPending || descriptorWriting || synchronized(descriptorQueue) { descriptorQueue.isNotEmpty() }) return
        timeSyncPending = false
        syncCurrentTime(g)
    }

    private fun syncCurrentTime(g: BluetoothGatt) {
        try {
            val c = g.getService(CURRENT_TIME_SERVICE)?.getCharacteristic(CURRENT_TIME) ?: return
            val p = c.properties
            if ((p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) == 0) {
                EasyHealthDiagnostics.record("BLE current time characteristic is not writable: " + c.uuid + ", properties=" + p)
                return
            }
            val now = java.util.Calendar.getInstance()
            val year = now.get(java.util.Calendar.YEAR)
            val bytes = byteArrayOf(
                (year and 0xff).toByte(), ((year shr 8) and 0xff).toByte(),
                (now.get(java.util.Calendar.MONTH) + 1).toByte(),
                now.get(java.util.Calendar.DAY_OF_MONTH).toByte(),
                now.get(java.util.Calendar.HOUR_OF_DAY).toByte(),
                now.get(java.util.Calendar.MINUTE).toByte(),
                now.get(java.util.Calendar.SECOND).toByte(),
                ((now.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7 + 1).toByte(),
                0, 0
            )
            c.writeType = if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0)
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            c.value = bytes
            val started = g.writeCharacteristic(c)
            EasyHealthDiagnostics.record("BLE current time sync requested: started=" + started + ", payload=" + bytes.joinToString("") { "%02X".format(it) })
        } catch (e: Exception) {
            EasyHealthDiagnostics.record("BLE current time sync failed: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun parseWeightMeasurement(b: ByteArray): MeterReading? {
        if (b.size < 3) {
            EasyHealthDiagnostics.record("BLE weight packet too short: " + b.size)
            return null
        }
        return try {
            val flags = b[0].toInt() and 0xff
            val raw = sfloat(b[1], b[2])
            val kg = if ((flags and 0x01) != 0) raw * 0.45359237 else raw
            if (!kg.isFinite() || kg <= 0.0 || kg > 500.0) {
                EasyHealthDiagnostics.record("BLE weight packet rejected: flags=" + flags + ", raw=" + raw)
                return null
            }
            MeterReading("체중", String.format(java.util.Locale.US, "%.2f", kg), System.currentTimeMillis(), (System.nanoTime() and 0x7fffffff).toInt())
        } catch (e: Exception) {
            EasyHealthDiagnostics.record("BLE weight parse failed: " + (e.message ?: e.javaClass.simpleName))
            null
        }
    }

    private fun writeNextDescriptor(g: BluetoothGatt) {
        if (descriptorWriting) return
        val next = synchronized(descriptorQueue) { if (descriptorQueue.isEmpty()) null else descriptorQueue.removeFirst() } ?: return
        descriptorWriting = true
        try {
            if (!g.writeDescriptor(next)) { descriptorWriting = false; writeNextDescriptor(g) }
        } catch (_: Exception) {
            descriptorWriting = false
        }
    }

    private fun writeRacp(g: BluetoothGatt, value: ByteArray) {
        try {
            val c = g.getService(GLUCOSE_SERVICE)?.getCharacteristic(RACP) ?: return
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = value
            g.writeCharacteristic(c)
        } catch (_: Exception) { }
    }

    private fun serviceHasContext(g: BluetoothGatt): Boolean =
        g.getService(GLUCOSE_SERVICE)?.getCharacteristic(CONTEXT) != null

    // Bluetooth SIG Blood Pressure Measurement (0x2A35).
    private fun parseBloodPressure(b: ByteArray): MeterReading? {
        if (b.size < 7) return null
        return try {
            var p = 0
            val flags = b[p++].toInt() and 0xff
            val systolicRaw = sfloat(b[p], b[p + 1]); p += 2
            val diastolicRaw = sfloat(b[p], b[p + 1]); p += 2
            sfloat(b[p], b[p + 1]); p += 2 // mean arterial pressure
            val factor = if ((flags and 0x01) != 0) 7.50062 else 1.0
            val systolic = (systolicRaw * factor).toInt()
            val diastolic = (diastolicRaw * factor).toInt()
            if ((flags and 0x02) != 0) p += 7 // timestamp
            var pulse: Int? = null
            if ((flags and 0x04) != 0) { pulse = sfloat(b[p], b[p + 1]).toInt(); p += 2 }
            if ((flags and 0x08) != 0) p += 1 // user id
            if ((flags and 0x10) != 0) p += 2 // measurement status
            val value = if (pulse != null) "$systolic/$diastolic/$pulse" else "$systolic/$diastolic"
            MeterReading("혈압", value, System.currentTimeMillis(), (System.nanoTime() and 0x7fffffff).toInt())
        } catch (_: Exception) { null }
    }

    private fun parseMeasurement(b: ByteArray): MeterReading? {
        if (b.size < 12) return null
        return try {
            var p = 0
            val flags = b[p++].toInt() and 0xff
            val seq = u16(b, p); p += 2
            val year = u16(b, p); p += 2
            val month = b[p++].toInt() and 0xff
            val day = b[p++].toInt() and 0xff
            val hour = b[p++].toInt() and 0xff
            val minute = b[p++].toInt() and 0xff
            val second = b[p++].toInt() and 0xff
            var offset = 0
            if ((flags and 0x01) != 0) { offset = s16(b, p); p += 2 }
            val raw = sfloat(b[p], b[p + 1]); p += 2
            val mgdl = if ((flags and 0x04) == 0) raw * 100000.0 else raw * 18.0182
            if ((flags and 0x02) != 0) p++
            if ((flags and 0x08) != 0) p++
            val timestamp = if ((flags and 0x01) != 0) {
                java.time.LocalDateTime.of(year, month, day, hour, minute, second)
                    .toInstant(java.time.ZoneOffset.ofTotalSeconds(offset * 60)).toEpochMilli()
            } else {
                java.util.Calendar.getInstance().apply {
                    set(year, month - 1, day, hour, minute, second)
                    set(java.util.Calendar.MILLISECOND, 0)
                }.timeInMillis
            }
            MeterReading("혈당", String.format(java.util.Locale.US, "%.0f", mgdl), timestamp, seq)
        } catch (_: Exception) { null }
    }

    private fun parseContext(b: ByteArray): Pair<Int, Boolean>? {
        if (b.size < 3) return null
        return try {
            var p = 0
            val flags = b[p++].toInt() and 0xff
            val seq = u16(b, p); p += 2
            if ((flags and 0x80) != 0) p++
            if ((flags and 0x01) != 0) p += 3
            var mealType = -1
            if ((flags and 0x02) != 0 && p < b.size) mealType = b[p].toInt() and 0xff
            Pair(seq, mealType == 6)
        } catch (_: Exception) { null }
    }

    private fun sfloat(a: Byte, b: Byte): Double {
        val raw = ((b.toInt() and 0xff) shl 8) or (a.toInt() and 0xff)
        var mantissa = raw and 0x0fff
        var exponent = (raw shr 12) and 0x0f
        if (mantissa >= 0x0800) mantissa -= 0x1000
        if (exponent >= 0x08) exponent -= 0x10
        return mantissa * Math.pow(10.0, exponent.toDouble())
    }

    private fun u16(b: ByteArray, p: Int) = (b[p].toInt() and 0xff) or ((b[p + 1].toInt() and 0xff) shl 8)
    private fun s16(b: ByteArray, p: Int): Int = u16(b, p).let { if (it >= 0x8000) it - 0x10000 else it }

    private fun safeName(device: BluetoothDevice): String? =
        try { if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) device.name else null } catch (_: Exception) { null }

    private fun hasPermission(permission: String): Boolean =
        Build.VERSION.SDK_INT < 31 || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun closeGatt() {
        try { gatt?.disconnect(); gatt?.close() } catch (_: Exception) { }
        gatt = null
    }

    fun close() {
        stopScan()
        closeGatt()
    }
}
