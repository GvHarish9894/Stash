package com.techgv.stash.core.platform

/** What a backup says about where it was made: the device's [name] as its owner knows it, and the version of Stash. */
data class DeviceInfo(val name: String, val appVersion: String)
