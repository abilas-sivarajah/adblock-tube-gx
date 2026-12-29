package de.abilas.gxtube.util

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Kam die Anfrage gar nicht erst durch (kein Netz, Zeitüberschreitung)? Antworten mit Fehlercode zählen nicht dazu. */
internal fun isOffline(t: Throwable): Boolean =
    generateSequence(t) { it.cause }.take(8).any { it is UnknownHostException || it is SocketException || it is SocketTimeoutException }

/** Ob eine Verbindung da ist, über die man laut Android wirklich ins Internet kommt – jetzt und bei jeder Änderung. */
internal fun ConnectivityManager.online(): Flow<Boolean> = callbackFlow {
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            trySend(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        }

        override fun onLost(network: Network) {
            trySend(false)
        }
    }
    registerDefaultNetworkCallback(callback)
    awaitClose { unregisterNetworkCallback(callback) }
}
