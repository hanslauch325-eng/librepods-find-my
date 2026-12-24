package me.kavishdevar.librepods.utils

import io.github.libxposed.service.XposedService

object XposedServiceHolder {
    private val binding = kotlinx.coroutines.flow.MutableStateFlow<XposedService?>(null)
    internal val bindings: kotlinx.coroutines.flow.StateFlow<XposedService?> = binding

    var service: XposedService?
        get() = binding.value
        set(value) { binding.value = value }
}
