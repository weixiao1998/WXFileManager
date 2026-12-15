package dev.weixiao.wxfilemanager.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MainViewModelTest {

    @Test
    fun localLocationRequestCanBeConsumed() {
        val viewModel = MainViewModel()

        viewModel.requestLocalLocation("/storage/emulated/0/Download")
        assertEquals("/storage/emulated/0/Download", viewModel.localLocationRequest.value)

        viewModel.consumeLocalLocation()
        assertNull(viewModel.localLocationRequest.value)
    }

    @Test
    fun smbLocationRequestCarriesShareAndPath() {
        val viewModel = MainViewModel()

        viewModel.requestSmbLocation("Movies", "Action\\Trailer")
        assertEquals(
            MainViewModel.SmbLocationRequest("Movies", "Action\\Trailer"),
            viewModel.smbLocationRequest.value
        )

        viewModel.consumeSmbLocation()
        assertNull(viewModel.smbLocationRequest.value)
    }
}
