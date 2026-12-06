package app.musique.ui.viewmodel.bottomsheet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.musique.core.connect.NativeConnectDevicesClient
import app.musique.core.connect.ConnectTarget
import app.musique.core.connect.ConnectCommand
import app.musique.core.model.Device
import app.musique.core.spirc.SpircWrapper
import app.musique.data.repository.CollectionLease
import app.musique.data.repository.CollectionSessionState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class PlaybackDevicesViewModel @Inject constructor(
    deviceClient: NativeConnectDevicesClient,
    private val spircWrapper: SpircWrapper,
    sessions: CollectionSessionState,
) : ViewModel() {
    private val deviceControls = PlaybackDeviceControls(deviceClient, sessions, spircWrapper.isUsableFlow, viewModelScope)
    val deviceState = deviceControls.state
    val playback = spircWrapper.connectPlayback.snapshot
    val controlError = spircWrapper.connectPlayback.error

    fun setRemoteVolume(target: ConnectTarget, volume: Int) {
        spircWrapper.submitRemote(ConnectCommand(target, "volume", volume.toLong()))
    }

    fun selectDevice(device: Device, expectedLease: CollectionLease?) = deviceControls.select(device, expectedLease)
    suspend fun makeActive(expectedLease: CollectionLease?) = deviceControls.takeOver(expectedLease)
    suspend fun loadDevices() = deviceControls.refresh()
    suspend fun observeDevices() = deviceControls.observe()
}
