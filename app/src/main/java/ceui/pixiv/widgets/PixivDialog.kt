package ceui.pixiv.widgets

import android.os.Bundle
import android.view.View
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModel
import ceui.lisa.R
import ceui.pixiv.ui.common.NavFragmentViewModel
import kotlinx.coroutines.CompletableDeferred

class DialogViewModel : ViewModel() {
    val alertTaskPool = hashMapOf<String, CompletableDeferred<Boolean>>()
}

open class PixivDialog(layoutId: Int) : DialogFragment(layoutId) {

    protected val viewModel by activityViewModels<DialogViewModel>()
    private val fragmentViewModel: NavFragmentViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, R.style.TransparentDialogTheme)
    }

    open fun performCancel() {

    }

    override fun onStart() {
        super.onStart()
        dialog?.window?.setWindowAnimations(R.style.dialog_animation_fade)
        dialog?.setOnCancelListener {
            performCancel()
        }
    }


    open fun onViewFirstCreated(view: View) {

    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)


        if (fragmentViewModel.viewCreatedTime.value == null) {
            onViewFirstCreated(view)
        }

        fragmentViewModel.viewCreatedTime.value = System.currentTimeMillis()
    }
}