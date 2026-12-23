package wattsync.core.model

enum class BackendType {
    LOCAL,
    WEBDAV,
    FILEN_IO,
    SFTP,
    MEGA_IO,
    PROTON_DRIVE,
}

enum class SyncMode {
    TWO_WAY,
    BACKUP,
}

enum class ConflictPolicy {
    NEWEST_WINS,
    SOURCE_WINS,
    TARGET_WINS,
    KEEP_BOTH,
    MANUAL,
}

enum class DeletionPolicy {
    PROPAGATE,
    KEEP_ON_TARGET,
    VERSIONED,
}

enum class SideEncryption {
    PLAIN,
    CRYPTOMATOR_VAULT,
}

enum class PassphraseHandling {
    CACHED_IN_SECRET_STORE,
    PROMPT_BEFORE_RUN,
}

enum class SftpAuthMode {
    PASSWORD,
    PRIVATE_KEY,
}
