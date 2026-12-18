package br.com.cadista.ledtestes

import android.Manifest
import android.app.Activity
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
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID

class MainActivity : Activity() {

    private data class FoundDevice(
        val device: BluetoothDevice,
        val name: String,
        val rssi: Int,
        val services: List<UUID>,
        val score: Int
    )

    private val handler = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, FoundDevice>()
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writing = false
    private var scanning = false
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var connectedName: String? = null
    private var servicesDiscovered = false
    private var discoverAttempts = 0

    private lateinit var statusView: TextView
    private lateinit var devicesLayout: LinearLayout
    private lateinit var logView: TextView
    private lateinit var scanButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var effectIdView: TextView
    private lateinit var favoritesView: TextView
    private var currentEffectId = 1
    private val favoriteEffects = sortedSetOf<Int>()

    private val adapter: BluetoothAdapter?
        get() = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val address = device.address ?: return
            val advertisedName = result.scanRecord?.deviceName
            val name = advertisedName ?: safeDeviceName(device) ?: "(sem nome)"
            val services = result.scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
            val score = scoreDevice(name, services)
            val previous = found[address]
            if (previous == null || result.rssi > previous.rssi) {
                found[address] = FoundDevice(device, name, result.rssi, services, score)
                renderDevices()
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            scanButton.text = "Procurar fita"
            log("A busca Bluetooth falhou (código $errorCode).")
            setStatus("Busca falhou. Verifique o Bluetooth e tente novamente.")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            runOnUiThread {
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        log("Conectado (status $status). Procurando serviços…")
                        setStatus("Conectado a ${connectedName ?: "fita"}. Procurando serviços…")
                        disconnectButton.isEnabled = true
                        servicesDiscovered = false
                        discoverAttempts = 0
                        discoverServicesWithRetry(gatt)
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        log("Desconectado (status $status).")
                        setStatus("Desconectado.")
                        writeCharacteristic = null
                        servicesDiscovered = false
                        writing = false
                        writeQueue.clear()
                        disconnectButton.isEnabled = false
                        if (this@MainActivity.gatt === gatt) {
                            this@MainActivity.gatt = null
                        }
                        gatt.close()
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            runOnUiThread {
                servicesDiscovered = true
                log("Serviços descobertos (status $status):")
                var fallback: BluetoothGattCharacteristic? = null
                for (service in gatt.services) {
                    log("  Serviço ${shortUuid(service.uuid)}")
                    for (characteristic in service.characteristics) {
                        log(
                            "    Característica ${shortUuid(characteristic.uuid)} " +
                                "propriedades=${characteristic.properties}"
                        )
                        val writable =
                            characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ||
                                characteristic.properties and
                                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
                        if (writable && fallback == null) fallback = characteristic
                        if (characteristic.uuid == UUID_FFF3) {
                            writeCharacteristic = characteristic
                        }
                        if (characteristic.uuid == UUID_FFF4) {
                            enableNotifications(gatt, characteristic)
                        }
                    }
                }
                if (writeCharacteristic == null) writeCharacteristic = fallback
                val chosen = writeCharacteristic
                if (chosen == null) {
                    setStatus("Conectado, mas nenhuma característica de escrita foi encontrada.")
                    log("Nenhuma característica gravável encontrada.")
                } else {
                    setStatus("Conectado e pronto para testar.")
                    log("Comandos serão enviados para ${shortUuid(chosen.uuid)}.")
                    Toast.makeText(this@MainActivity, "Fita conectada", Toast.LENGTH_SHORT).show()
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            runOnUiThread {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Escrita retornou status $status.")
                }
                writing = false
                handler.postDelayed({ drainWriteQueue() }, 60)
            }
        }

        // Android 12 e anteriores chamam esta versão de dois argumentos.
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val value = characteristic.value ?: return
            runOnUiThread {
                log("Resposta ${shortUuid(characteristic.uuid)}: ${value.toHex()}")
            }
        }

        // Android 13 e posteriores chamam esta versão com o valor separado.
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            runOnUiThread {
                log("Resposta ${shortUuid(characteristic.uuid)}: ${value.toHex()}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("ledtestes", Context.MODE_PRIVATE)
        currentEffectId = prefs.getInt("currentEffectId", 1)
        favoriteEffects.addAll(
            prefs.getString("favoriteEffects", "")!!
                .split(",").mapNotNull { it.trim().toIntOrNull() }
        )
        buildUi()
        log("LED Testes v0.4 — fita de 66 LEDs; mapeamento dos efeitos internos.")
        log("Feche o MR Star antes de conectar, pois a fita aceita uma conexão por vez.")
        ensurePermissions()
    }

    override fun onDestroy() {
        stopScan()
        gatt?.disconnect()
        gatt?.close()
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(28))
        }

        root.addView(TextView(this).apply {
            text = "LED Testes"
            textSize = 30f
            setTextColor(Color.rgb(27, 94, 32))
            gravity = Gravity.CENTER
        }, matchWrap())

        root.addView(TextView(this).apply {
            text = "Teste de conexão com a fita MR Star, sem PIN nem senha."
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        }, matchWrap())

        statusView = TextView(this).apply {
            text = "Pronto para procurar a fita."
            textSize = 17f
            setTextColor(Color.rgb(27, 94, 32))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.rgb(232, 245, 233))
        }
        root.addView(statusView, matchWrap(bottom = 12))

        val topButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        scanButton = Button(this).apply {
            text = "Procurar fita"
            setOnClickListener { if (scanning) stopScan() else startScan() }
        }
        disconnectButton = Button(this).apply {
            text = "Desconectar"
            isEnabled = false
            setOnClickListener { disconnect() }
        }
        topButtons.addView(scanButton, weighted())
        topButtons.addView(disconnectButton, weighted())
        root.addView(topButtons, matchWrap(bottom = 8))

        root.addView(sectionTitle("Aparelhos encontrados"))
        devicesLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(devicesLayout, matchWrap(bottom = 12))
        renderDevices()

        root.addView(sectionTitle("Teste rápido"))
        val powerRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        powerRow.addView(Button(this).apply {
            text = "Ligar"
            setOnClickListener { sendPower(true) }
        }, weighted())
        powerRow.addView(Button(this).apply {
            text = "Desligar"
            setOnClickListener { sendPower(false) }
        }, weighted())
        root.addView(powerRow, matchWrap(bottom = 6))

        root.addView(sectionTitle("Cor fixa"))
        val colors = listOf(
            "Vermelho" to 0,
            "Verde" to 120,
            "Azul" to 240,
            "Amarelo" to 60,
            "Ciano" to 180,
            "Magenta" to 300
        )
        var colorRow: LinearLayout? = null
        colors.forEachIndexed { index, (label, hue) ->
            if (index % 3 == 0) {
                colorRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                root.addView(colorRow, matchWrap(bottom = 4))
            }
            colorRow?.addView(Button(this).apply {
                text = label
                setOnClickListener { sendColor(hue, 1000) }
            }, weighted())
        }
        root.addView(Button(this).apply {
            text = "Branco"
            setOnClickListener { sendColor(0, 0) }
        }, matchWrap(bottom = 8))

        root.addView(sliderLabel("Brilho"))
        root.addView(SeekBar(this).apply {
            max = 100
            progress = 80
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    sendBrightness(seekBar?.progress ?: 80)
                }
            })
        }, matchWrap(bottom = 8))

        root.addView(sectionTitle("Efeitos internos"))
        val effects = listOf(
            "Automático" to 0x01,
            "Água 7 cores" to 0x37,
            "Rastro vermelho" to 0x4D,
            "Correndo vermelho" to 0x54,
            "Abrir/fechar" to 0x23,
            "Simfonia" to 0x02
        )
        var effectRow: LinearLayout? = null
        effects.forEachIndexed { index, (label, effectId) ->
            if (index % 2 == 0) {
                effectRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                root.addView(effectRow, matchWrap(bottom = 4))
            }
            effectRow?.addView(Button(this).apply {
                text = label
                setOnClickListener { sendEffect(effectId) }
            }, weighted())
        }

        root.addView(sectionTitle("Mapear efeitos (um por um)"))
        effectIdView = TextView(this).apply {
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(27, 94, 32))
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(effectIdView, matchWrap())
        val navRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        navRow.addView(Button(this).apply {
            text = "−10"
            setOnClickListener { stepEffect(-10) }
        }, weighted())
        navRow.addView(Button(this).apply {
            text = "◀ Anterior"
            setOnClickListener { stepEffect(-1) }
        }, weighted())
        navRow.addView(Button(this).apply {
            text = "Próximo ▶"
            setOnClickListener { stepEffect(1) }
        }, weighted())
        navRow.addView(Button(this).apply {
            text = "+10"
            setOnClickListener { stepEffect(10) }
        }, weighted())
        root.addView(navRow, matchWrap(bottom = 4))
        val favRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        favRow.addView(Button(this).apply {
            text = "Repetir este efeito"
            setOnClickListener { applyEffect(currentEffectId) }
        }, weighted())
        favRow.addView(Button(this).apply {
            text = "★ Favorito"
            setOnClickListener { toggleFavorite() }
        }, weighted())
        root.addView(favRow, matchWrap(bottom = 4))
        favoritesView = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(2), 0, dp(6))
        }
        root.addView(favoritesView, matchWrap())
        updateEffectExplorer()

        root.addView(sliderLabel("Velocidade do efeito"))
        root.addView(SeekBar(this).apply {
            max = 100
            progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    sendSpeed(seekBar?.progress ?: 50)
                }
            })
        }, matchWrap(bottom = 4))

        root.addView(Switch(this).apply {
            text = "Inverter direção do efeito"
            textSize = 16f
            setOnCheckedChangeListener { _, checked -> sendReverse(checked) }
        }, matchWrap(bottom = 8))

        root.addView(Button(this).apply {
            text = "Definir quantidade: 66 LEDs"
            setOnClickListener { sendLedCount(66) }
        }, matchWrap(bottom = 14))

        root.addView(sectionTitle("Registro"))
        logView = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(Color.rgb(245, 245, 245))
        }
        root.addView(logView, matchWrap(bottom = 8))

        root.addView(Button(this).apply {
            text = "Compartilhar registro"
            setOnClickListener { shareLog() }
        }, matchWrap())

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun startScan() {
        if (!ensurePermissions()) return
        val bluetoothAdapter = adapter
        if (bluetoothAdapter == null) {
            setStatus("Este aparelho não tem Bluetooth LE.")
            return
        }
        if (!bluetoothAdapter.isEnabled) {
            setStatus("Ligue o Bluetooth e tente novamente.")
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            return
        }
        if (Build.VERSION.SDK_INT <= 30 && !isLocationEnabled()) {
            setStatus("No Android 11, ligue também a localização para procurar aparelhos BLE.")
            log("Localização desligada: a busca BLE pode não encontrar a fita.")
        }
        val scanner = bluetoothAdapter.bluetoothLeScanner
        if (scanner == null) {
            setStatus("Busca Bluetooth LE indisponível.")
            return
        }
        found.clear()
        renderDevices()
        scanning = true
        scanButton.text = "Parar busca"
        setStatus("Procurando por 15 segundos…")
        log("Busca iniciada.")
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, scanCallback)
        } catch (e: SecurityException) {
            scanning = false
            scanButton.text = "Procurar fita"
            log("Permissão negada ao iniciar a busca: ${e.message}")
            ensurePermissions()
            return
        }
        handler.postDelayed({
            if (scanning) {
                stopScan()
                setStatus("Busca terminada. Toque no aparelho provável para conectar.")
            }
        }, 15_000)
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        if (::scanButton.isInitialized) scanButton.text = "Procurar fita"
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: SecurityException) {
            // Sem permissão não há busca ativa para parar.
        }
        log("Busca parada. ${found.size} aparelho(s) encontrado(s).")
    }

    private fun renderDevices() {
        if (!::devicesLayout.isInitialized) return
        devicesLayout.removeAllViews()
        if (found.isEmpty()) {
            devicesLayout.addView(TextView(this).apply {
                text = "Nenhum aparelho ainda. Toque em “Procurar fita”."
                textSize = 15f
                setPadding(0, dp(4), 0, dp(4))
            }, matchWrap())
            return
        }
        val sorted = found.values.sortedWith(
            compareByDescending<FoundDevice> { it.score }.thenByDescending { it.rssi }
        )
        for (item in sorted) {
            val likely = if (item.score > 0) "★ provável fita\n" else ""
            val servicesText = if (item.services.isEmpty()) {
                "serviços não anunciados"
            } else {
                "serviços: " + item.services.joinToString { shortUuid(it) }
            }
            devicesLayout.addView(Button(this).apply {
                text = "$likely${item.name}\n${item.device.address} · sinal ${item.rssi} dBm\n$servicesText"
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { connect(item) }
            }, matchWrap(bottom = 6))
        }
    }

    private fun discoverServicesWithRetry(gatt: BluetoothGatt) {
        if (servicesDiscovered || this.gatt !== gatt) return
        discoverAttempts++
        val started = try {
            gatt.discoverServices()
        } catch (e: SecurityException) {
            log("Permissão negada ao procurar serviços: ${e.message}")
            false
        }
        log("Procurando serviços (tentativa $discoverAttempts, início aceito: $started)…")
        if (discoverAttempts < 4) {
            handler.postDelayed({ discoverServicesWithRetry(gatt) }, 3_000)
        } else {
            handler.postDelayed({
                if (!servicesDiscovered && this.gatt === gatt) {
                    setStatus("Conectado, mas a fita não respondeu à procura de serviços.")
                    log("A fita não respondeu à procura de serviços após $discoverAttempts tentativas.")
                    log("Desligue e ligue a fita da tomada/USB, feche o MR Star e tente de novo.")
                }
            }, 3_000)
        }
    }

    private fun connect(item: FoundDevice) {
        if (!ensurePermissions()) return
        stopScan()
        disconnect(closeOnly = true)
        connectedName = item.name
        setStatus("Conectando a ${item.name}…")
        log("Conectando a ${item.name} (${item.device.address}).")
        try {
            gatt = item.device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            log("Permissão negada ao conectar: ${e.message}")
            ensurePermissions()
        }
    }

    private fun disconnect(closeOnly: Boolean = false) {
        val current = gatt ?: return
        try {
            current.disconnect()
        } catch (_: SecurityException) {
            // Ignora: o fechamento abaixo continua.
        }
        if (closeOnly) {
            current.close()
            gatt = null
            writeCharacteristic = null
        }
    }

    private fun enableNotifications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) {
        try {
            gatt.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(UUID_CCCD) ?: return
            @Suppress("DEPRECATION")
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        } catch (e: SecurityException) {
            log("Não foi possível ativar notificações: ${e.message}")
        }
    }

    private fun stepEffect(delta: Int) {
        applyEffect((currentEffectId + delta).coerceIn(0, 255))
    }

    private fun applyEffect(id: Int) {
        currentEffectId = id
        saveExplorerState()
        updateEffectExplorer()
        sendEffect(id)
    }

    private fun toggleFavorite() {
        if (favoriteEffects.contains(currentEffectId)) {
            favoriteEffects.remove(currentEffectId)
            log("Efeito $currentEffectId removido dos favoritos.")
        } else {
            favoriteEffects.add(currentEffectId)
            log("★ Efeito $currentEffectId marcado como favorito.")
        }
        saveExplorerState()
        updateEffectExplorer()
    }

    private fun saveExplorerState() {
        getSharedPreferences("ledtestes", Context.MODE_PRIVATE).edit()
            .putInt("currentEffectId", currentEffectId)
            .putString("favoriteEffects", favoriteEffects.joinToString(","))
            .apply()
    }

    private fun updateEffectExplorer() {
        if (::effectIdView.isInitialized) {
            val star = if (favoriteEffects.contains(currentEffectId)) " ★" else ""
            effectIdView.text =
                "Efeito $currentEffectId  (0x${currentEffectId.toString(16).uppercase(Locale.US)})$star"
        }
        if (::favoritesView.isInitialized) {
            favoritesView.text = if (favoriteEffects.isEmpty()) {
                "Favoritos: nenhum ainda. Percorra com Anterior/Próximo e marque os que gostar."
            } else {
                "Favoritos: " + favoriteEffects.joinToString(", ")
            }
        }
    }

    private fun sendPower(on: Boolean) {
        sendFrame(byteArrayOf(0xBC.toByte(), 0x01, 0x01, if (on) 0x01 else 0x00, 0x55), if (on) "Ligar" else "Desligar")
    }

    private fun sendColor(hue: Int, saturation: Int) {
        sendFrame(
            frame(
                0x04,
                byteArrayOf(
                    hi(hue), lo(hue), hi(saturation), lo(saturation), 0x00, 0x00
                )
            ),
            "Cor matiz=$hue saturação=$saturation"
        )
    }

    private fun sendBrightness(percent: Int) {
        val value = (percent.coerceIn(0, 100) * 1024 / 100).coerceAtLeast(10)
        sendFrame(
            frame(0x05, byteArrayOf(hi(value), lo(value), 0, 0, 0, 0)),
            "Brilho $percent%"
        )
    }

    private fun sendEffect(effectId: Int) {
        sendFrame(frame(0x06, byteArrayOf(hi(effectId), lo(effectId))), "Efeito 0x${effectId.toString(16).uppercase(Locale.US)}")
    }

    private fun sendReverse(reverse: Boolean) {
        // Na integração conhecida: 1 = direção normal, 0 = invertida.
        sendFrame(frame(0x07, byteArrayOf(if (reverse) 0x00 else 0x01)), "Direção ${if (reverse) "invertida" else "normal"}")
    }

    private fun sendSpeed(percent: Int) {
        sendFrame(frame(0x08, byteArrayOf(percent.coerceIn(0, 100).toByte())), "Velocidade $percent")
    }

    private fun sendLedCount(count: Int) {
        sendFrame(frame(0x03, byteArrayOf(hi(count), lo(count))), "Quantidade de LEDs: $count")
    }

    private fun frame(opcode: Int, args: ByteArray): ByteArray {
        return byteArrayOf(0xBC.toByte(), opcode.toByte(), args.size.toByte()) + args + byteArrayOf(0x55)
    }

    private fun sendFrame(bytes: ByteArray, label: String) {
        if (gatt == null || writeCharacteristic == null) {
            Toast.makeText(this, "Conecte na fita primeiro", Toast.LENGTH_SHORT).show()
            log("Comando não enviado ($label): sem conexão pronta.")
            return
        }
        log("$label → ${bytes.toHex()}")
        writeQueue.add(bytes)
        drainWriteQueue()
    }

    private fun drainWriteQueue() {
        if (writing) return
        val currentGatt = gatt ?: return
        val characteristic = writeCharacteristic ?: return
        val next = writeQueue.poll() ?: return
        writing = true
        try {
            characteristic.writeType =
                if (characteristic.properties and
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
                ) {
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                } else {
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
            @Suppress("DEPRECATION")
            characteristic.value = next
            @Suppress("DEPRECATION")
            val accepted = currentGatt.writeCharacteristic(characteristic)
            if (!accepted) {
                log("O Android não aceitou a escrita; tentando de novo…")
                writing = false
                writeQueue.addFirst(next)
                handler.postDelayed({ drainWriteQueue() }, 250)
            } else if (characteristic.writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) {
                // Sem resposta, libera a fila depois de uma pequena pausa.
                handler.postDelayed({
                    writing = false
                    drainWriteQueue()
                }, 90)
            }
        } catch (e: SecurityException) {
            writing = false
            log("Permissão negada ao enviar comando: ${e.message}")
            ensurePermissions()
        }
    }

    private fun ensurePermissions(): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = needed.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return true
        requestPermissions(missing.toTypedArray(), 1001)
        setStatus("Permita o acesso ao Bluetooth para procurar a fita.")
        return false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                setStatus("Permissão concedida. Toque em “Procurar fita”.")
            } else {
                setStatus("Permissão negada. Sem ela, o app não encontra a fita.")
            }
        }
    }

    private fun isLocationEnabled(): Boolean {
        val manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return try {
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) {
            false
        }
    }

    private fun safeDeviceName(device: BluetoothDevice): String? {
        return try {
            device.name
        } catch (_: SecurityException) {
            null
        }
    }

    private fun scoreDevice(name: String, services: List<UUID>): Int {
        var score = 0
        val upper = name.uppercase(Locale.US)
        if (upper.contains("GATT")) score += 50
        if (upper.contains("MRSTAR") || upper.contains("MR STAR")) score += 50
        if (upper.contains("DEMO")) score += 30
        if (upper.contains("LED")) score += 10
        if (services.any { it == UUID_2022 }) score += 40
        if (services.any { it == UUID_FFF0 }) score += 40
        return score
    }

    private fun shareLog() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Registro do LED Testes")
            putExtra(Intent.EXTRA_TEXT, "Favoritos: " + favoriteEffects.joinToString(", ") + "\n\n" + logView.text.toString())
        }
        startActivity(Intent.createChooser(intent, "Compartilhar registro"))
    }

    private fun setStatus(text: String) {
        runOnUiThread { statusView.text = text }
    }

    private fun log(message: String) {
        runOnUiThread {
            if (::logView.isInitialized) {
                val current = logView.text.toString()
                logView.text = if (current.isEmpty()) message else "$current\n$message"
            }
        }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 19f
        setTextColor(Color.rgb(27, 94, 32))
        setPadding(0, dp(10), 0, dp(6))
    }

    private fun sliderLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 16f
        setPadding(0, dp(8), 0, 0)
    }

    private fun matchWrap(bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(bottom) }

    private fun weighted(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(4)
            marginStart = dp(4)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun hi(value: Int): Byte = ((value shr 8) and 0xFF).toByte()
    private fun lo(value: Int): Byte = (value and 0xFF).toByte()

    private fun shortUuid(uuid: UUID): String {
        val text = uuid.toString().uppercase(Locale.US)
        return if (text.startsWith("0000") && text.endsWith("-0000-1000-8000-00805F9B34FB")) {
            "0x" + text.substring(4, 8)
        } else {
            text
        }
    }

    private fun ByteArray.toHex(): String =
        joinToString(" ") { "%02X".format(Locale.US, it.toInt() and 0xFF) }

    companion object {
        private val UUID_2022: UUID = UUID.fromString("00002022-0000-1000-8000-00805f9b34fb")
        private val UUID_FFF0: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        private val UUID_FFF3: UUID = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb")
        private val UUID_FFF4: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
        private val UUID_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
