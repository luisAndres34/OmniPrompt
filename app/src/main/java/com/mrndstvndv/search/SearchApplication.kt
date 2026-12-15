package com.mrndstvndv.search

import android.app.Application
import com.mrndstvndv.search.di.AppContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SearchApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        configureRecompositionDebugging()
        container = AppContainer(this)
        container.applicationScope.launch(Dispatchers.IO) {
            container.settingsRepository
            container.rankingRepository
            container.aliasRepository
            container.appSearchSettingsRepo
            container.appListRepository.initialize()
        }
    }
}
