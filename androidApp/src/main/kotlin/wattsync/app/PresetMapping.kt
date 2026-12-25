package wattsync.app

import wattsync.core.model.BackendPreset

fun StoredEndpoint.toPreset(id: String, name: String, createdAtEpochMillis: Long) = BackendPreset(
    id = id,
    name = name,
    type = type,
    location = location,
    rootPath = rootPath,
    username = username,
    domain = domain,
    port = port,
    hostKeyFingerprint = hostKeyFingerprint,
    authMode = authMode,
    createdAtEpochMillis = createdAtEpochMillis,
)

fun BackendPreset.toEndpoint() = StoredEndpoint(
    type = type,
    location = location,
    rootPath = rootPath,
    username = username,
    domain = domain,
    port = port,
    hostKeyFingerprint = hostKeyFingerprint,
    authMode = authMode,
)
