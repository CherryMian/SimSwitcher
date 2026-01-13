package com.yumian.simswitcher

import android.app.NotificationChannel
import android.app.NotificationManager

import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.telephony.SubscriptionManager

import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.util.concurrent.Executors
import android.os.Handler
import android.os.Looper

class SimSwitchTileService : TileService() {

    private val CHANNEL_ID = "sim_switch_channel"
    private val executor = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()

        val action = {
            executor.execute {
                performSwitch()
            }
        }

        if (isLocked) {
            unlockAndRun {
                action()
            }
        } else {
            action()
        }
    }

    private fun runOnMainThread(block: () -> Unit) {
        handler.post(block)
    }

    private fun performSwitch() {
        if (isAirplaneModeOn()) {
            runOnMainThread {
                Toast.makeText(this, "Cannot switch SIM in Airplane Mode", Toast.LENGTH_SHORT).show()
                updateTileState()
            }
            return
        }

        val permission = checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
        if (permission != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            runOnMainThread {
                Toast.makeText(this, "Please open app and grant permissions", Toast.LENGTH_LONG).show()
            }
             return
        }

        val subManager = getSystemService(TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        val subList = subManager.activeSubscriptionInfoList

        if (subList == null || subList.size < 2) {
            runOnMainThread {
                Toast.makeText(this, "Need at least 2 active SIMs", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val currentDataSubId = SubscriptionManager.getDefaultDataSubscriptionId()

        // Find the other SIM
        val targetSub = subList.firstOrNull { it.subscriptionId != currentDataSubId }

        if (targetSub != null) {
            switchSim(targetSub.subscriptionId, targetSub.countryIso, targetSub.simSlotIndex)
        } else {
             // Fallback to first if available and different
             val first = subList[0]
             if (first.subscriptionId != currentDataSubId) {
                 switchSim(first.subscriptionId, first.countryIso, first.simSlotIndex)
             } else {
                 runOnMainThread {
                    Toast.makeText(this, "Already on this SIM", Toast.LENGTH_SHORT).show()
                 }
             }
        }
    }

    private fun switchSim(subId: Int, countryIso: String, simSlotIndex: Int) {
        Log.d("SimSwitcher", "Attempting to switch to subId: $subId, slot: $simSlotIndex, country: $countryIso")

        // 0. Pre-emptively disable data to ensure a clean switch state
        runRootCommand("svc data disable")

        // Strategy: Update Settings, restart phone process, then enable data.
        // This is more reliable on recent Android versions (12+).

        // 1. Set the new default data SIM
        val setSimCmds = listOf(
            "settings put global multi_sim_data_call $subId",
            "settings put global user_preferred_data_sub $subId"
        )

        var successCount = 0
        for (cmd in setSimCmds) {
            if (runRootCommand(cmd).success) successCount++
        }

        // We need at least one of these to succeed.
        if (successCount == 0) {
            Log.e("SimSwitcher", "Failed to apply settings to switch SIM.")
            runOnMainThread {
                Toast.makeText(this, "Failed to switch SIM", Toast.LENGTH_SHORT).show()
            }
            return
        }

        // 2. Restart phone process to force reload settings
        Log.d("SimSwitcher", "Settings updated. Restarting phone process to apply changes...")
        runRootCommand("killall com.android.phone")

        // 3. Wait for phone process and Enable Mobile Data repeatedly
        // The phone process restart can take several seconds. We try enabling data in a loop.
        Log.d("SimSwitcher", "Waiting for phone process and enabling data...")

        val maxRetries = 6
        for (i in 1..maxRetries) {
            try {
                // Wait a bit before each attempt.
                // First wait needs to be longer to allow process to restart.
                Thread.sleep(if (i == 1) 5000 else 2000)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                Log.w("SimSwitcher", "Sleep interrupted", e)
                break
            }

            Log.d("SimSwitcher", "Enable data attempt $i/$maxRetries")
            // Try both methods to enable data
            runRootCommand("svc data enable")
            runRootCommand("settings put global mobile_data 1")
        }

        Log.d("SimSwitcher", "Switch sequence completed.")
        runOnMainThread {
            showNotification(countryIso)
            updateTileState(overrideLabel = "SIM${simSlotIndex + 1}")
        }
    }

    private fun updateTileState(overrideLabel: String? = null) {
        val tile = qsTile ?: return

        if (isAirplaneModeOn()) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.label = "Airplane Mode"
            tile.updateTile()
            return
        }

        tile.state = Tile.STATE_ACTIVE // Always active unless airplane mode? Or maybe Inactive if not current data sim?
        // User wants a button to switch. If it's a toggle, maybe indicate current state.
        // Requirement 4: Show sim sequence number SIM1, SIM2.

        val permission = checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
        if (permission == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            val currentDataSubId = SubscriptionManager.getDefaultDataSubscriptionId()
            val subManager = getSystemService(TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
            val subList = subManager.activeSubscriptionInfoList

            val currentSub = subList?.find { it.subscriptionId == currentDataSubId }
            if (currentSub != null) {
                tile.label = "SIM${currentSub.simSlotIndex + 1}"
            } else {
                tile.label = "No Data SIM"
            }
        } else {
             tile.label = "Need Perms"
             tile.state = Tile.STATE_INACTIVE
        }

        if (overrideLabel != null) {
            tile.label = overrideLabel
        }

        tile.updateTile()
    }

    private fun isAirplaneModeOn(): Boolean {
        return Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
    }

    private fun showNotification(countryIso: String) {
        val flag = getFlagEmoji(countryIso)
        val text = "CC: ${countryIso.uppercase()} $flag"

        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        val channel = NotificationChannel(CHANNEL_ID, "Sim Switcher", NotificationManager.IMPORTANCE_HIGH)
        notificationManager.createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sim_card)
            .setContentTitle("Data Sim Switched")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(1, notification)
    }

    private fun getFlagEmoji(countryCode: String?): String {
        if (countryCode.isNullOrEmpty() || countryCode.length != 2) return ""
        val upper = countryCode.uppercase()
        val firstLetter = Character.codePointAt(upper, 0) - 0x41 + 0x1F1E6
        val secondLetter = Character.codePointAt(upper, 1) - 0x41 + 0x1F1E6
        return String(Character.toChars(firstLetter)) + String(Character.toChars(secondLetter))
    }

    private data class CommandResult(val success: Boolean, val exitCode: Int, val output: String)

    private fun runRootCommand(command: String): CommandResult {
        var process: Process? = null
        var os: DataOutputStream? = null
        return try {
            Log.d("SimSwitcher", "Executing root command: $command")
            val p = Runtime.getRuntime().exec("su")
            process = p
            os = DataOutputStream(p.outputStream)
            os.writeBytes("$command\n")
            os.writeBytes("exit\n")
            os.flush()

            // Read output in separate threads to avoid locking
            val stdOut = StringBuilder()
            val stdErr = StringBuilder()

            val stdOutThread = Thread {
                try {
                    BufferedReader(InputStreamReader(p.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            stdOut.append(line).append("\n")
                        }
                    }
                } catch (_: Exception) { /* ignore */ }
            }

            val stdErrThread = Thread {
                try {
                    BufferedReader(InputStreamReader(p.errorStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            stdErr.append(line).append("\n")
                        }
                    }
                } catch (_: Exception) { /* ignore */ }
            }

            stdOutThread.start()
            stdErrThread.start()

            val exitCode = process.waitFor()
            stdOutThread.join()
            stdErrThread.join()

            val output = "ExitCode: $exitCode\nSTDOUT:\n$stdOut\nSTDERR:\n$stdErr"

            if (exitCode != 0) {
                Log.e("SimSwitcher", "Command failed. $output")
                CommandResult(false, exitCode, output)
            } else {
                 Log.d("SimSwitcher", "Command success. $output")
                 CommandResult(true, exitCode, output)
            }
        } catch (e: Exception) {
            Log.e("SimSwitcher", "Root command failed with Exception", e)
            CommandResult(false, -1, e.message ?: "Unknown Exception")
        } finally {
            try {
                os?.close()
                process?.destroy()
            } catch (_: Exception) {
                // ignore
            }
        }
    }
}
