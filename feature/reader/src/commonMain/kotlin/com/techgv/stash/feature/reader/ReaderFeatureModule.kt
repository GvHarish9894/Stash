package com.techgv.stash.feature.reader

import com.techgv.stash.core.model.ItemId
import com.techgv.stash.core.model.SpeechResult
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

/** `koinViewModel<ReaderViewModel> { parametersOf(itemId, markedRead, readerMode, speak) }`. */
val readerFeatureModule = module {
    viewModel { (id: ItemId, markedRead: Boolean, readerMode: Boolean?, speak: suspend (String, String) -> SpeechResult) ->
        ReaderViewModel(id, markedRead, readerMode, get(), get(), get(), get(), speak)
    }
}
