package io.github.gcbond.openhc.settings

internal enum class AnwHomeMode {
    WIRED, BOTH, SCAN;

    companion object {
        fun resolve(build: String, trial: Boolean, sdk: Int, display: String?, manufacturer: String?): AnwHomeMode {
            if (build != "nissanRelease" || sdk != 19 || display != "NTDA3_P350" ||
                !manufacturer.equals("HSAE", ignoreCase = true)
            ) return WIRED
            return if (trial) SCAN else BOTH
        }
    }
}
