package com.techgv.stash.core.platform

/**
 * What a backup says about where it was made: the device's [name] as its owner knows it, and the version of Stash. [id]
 * differs between two devices also when one was set up from a copy of the other.
 */
data class DeviceInfo(val id: String, val name: String, val appVersion: String)
