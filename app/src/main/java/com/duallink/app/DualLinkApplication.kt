package com.duallink.app

import android.app.Application
import com.duallink.app.downloader.DualLinkDownloadManager
import com.duallink.app.network.NetworkController
import com.duallink.app.rules.AppRulesRepository

class DualLinkApplication : Application() {
    lateinit var rulesRepository: AppRulesRepository
        private set
    lateinit var networkController: NetworkController
        private set
    lateinit var downloadManager: DualLinkDownloadManager
        private set

    override fun onCreate() {
        super.onCreate()
        rulesRepository = AppRulesRepository(this)
        networkController = NetworkController(this)
        downloadManager = DualLinkDownloadManager(this, networkController)
    }
}
