package com.xayah.databackup.feature.settings

import com.xayah.databackup.data.AppRepository
import com.xayah.databackup.util.BaseViewModel
import kotlinx.coroutines.flow.Flow

class AdvancedSettingsViewModel(private val mAppRepo: AppRepository) : BaseViewModel() {
    val isDetailedAppDataSelectionEnabled: Flow<Boolean> = mAppRepo.isDetailedAppDataSelectionEnabled

    fun setDetailedAppDataSelectionEnabled(isEnabled: Boolean) {
        withLock {
            mAppRepo.setDetailedAppDataSelectionEnabled(isEnabled)
        }
    }
}
