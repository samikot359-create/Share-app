package com.shareapp

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import java.io.File

class MainActivity : Activity() {
    private val client by lazy { Nearby.getConnectionsClient(this) }
    private val serviceId = "com.shareapp"
    private lateinit var status: TextView
    private var sending = false
    private var fileUri: Uri? = null
    private var fileName = "file"
    private var fileId = 0L
    private var received: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(50, 100, 50, 50)
        val send = Button(this)
        send.text = "Send a file"
        send.setOnClickListener { if (allowed()) pickFile() }
        val receive = Button(this)
        receive.text = "Receive"
        receive.setOnClickListener { if (allowed()) startReceive() }
        status = TextView(this)
        status.textSize = 18f
        status.text = "Choose Send or Receive"
        layout.addView(send)
        layout.addView(receive)
        layout.addView(status)
        setContentView(layout)
        allowed()
    }

    private fun allowed(): Boolean {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT <= 32) {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            list.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        val missing = list.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        return missing.isEmpty()
    }

    private fun say(text: String) = runOnUiThread { status.text = text }

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = "*/*"
        startActivityForResult(intent, 2)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (requestCode != 2 || resultCode != RESULT_OK) return
        fileUri = uri
        contentResolver.query(uri, null, null, null, null)?.use {
            val column = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (it.moveToFirst() && column >= 0) fileName = it.getString(column)
        }
        startSend()
    }

    private fun reset() {
        client.stopAllEndpoints()
        client.stopAdvertising()
        client.stopDiscovery()
    }

    private fun startReceive() {
        reset()
        sending = false
        val options = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_POINT_TO_POINT).build()
        client.startAdvertising("Receiver", serviceId, connection, options)
            .addOnSuccessListener { say("Waiting for sender...") }
            .addOnFailureListener { say("Error: ${it.message}") }
    }

    private fun startSend() {
        reset()
        sending = true
        val options = DiscoveryOptions.Builder()
            .setStrategy(Strategy.P2P_POINT_TO_POINT).build()
        client.startDiscovery(serviceId, discovery, options)
            .addOnSuccessListener { say("Searching for receiver...") }
            .addOnFailureListener { say("Error: ${it.message}") }
    }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            client.stopDiscovery()
            client.requestConnection("Sender", id, connection)
                .addOnFailureListener { say("Error: ${it.message}") }
        }

        override fun onEndpointLost(id: String) {}
    }

    private val connection = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Connect?")
                .setMessage("Code on both phones: ${info.authenticationDigits}")
                .setPositiveButton("Accept") { _, _ -> client.acceptConnection(id, payloads) }
                .setNegativeButton("Reject") { _, _ -> client.rejectConnection(id) }
                .show()
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            if (!result.status.isSuccess) {
                say("Connection failed")
                return
            }
            client.stopAdvertising()
            say("Connected")
            if (sending) sendFile(id)
        }

        override fun onDisconnected(id: String) {}
    }

    private fun sendFile(id: String) {
        val uri = fileUri ?: return
        val descriptor = contentResolver.openFileDescriptor(uri, "r") ?: return
        val file = Payload.fromFile(descriptor)
        fileId = file.id
        client.sendPayload(id, Payload.fromBytes(fileName.toByteArray()))
        client.sendPayload(id, file)
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            if (payload.type == Payload.Type.BYTES) {
                fileName = String(payload.asBytes()!!)
            } else if (payload.type == Payload.Type.FILE) {
                fileId = payload.id
                received = payload.asFile()?.asUri()
            }
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {
            if (update.payloadId != fileId) return
            if (update.status == PayloadTransferUpdate.Status.IN_PROGRESS) {
                if (update.totalBytes > 0) {
                    say("${update.bytesTransferred * 100 / update.totalBytes}%")
                }
            } else if (update.status == PayloadTransferUpdate.Status.SUCCESS) {
                if (sending) say("Sent: $fileName") else Thread { save() }.start()
            } else {
                say("Transfer failed")
            }
        }
    }

    private fun save() {
        val source = received ?: return
        try {
            val input = contentResolver.openInputStream(source)!!
            val output = if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues()
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                val target = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openOutputStream(target)!!
            } else {
                File(getExternalFilesDir(null), File(fileName).name).outputStream()
            }
            input.use { from -> output.use { to -> from.copyTo(to) } }
            contentResolver.delete(source, null, null)
            say("Saved: $fileName")
        } catch (e: Exception) {
            say("Could not save: ${e.message}")
        }
    }

    override fun onDestroy() {
        reset()
        super.onDestroy()
    }
}
