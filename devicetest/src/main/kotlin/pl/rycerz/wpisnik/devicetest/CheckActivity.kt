package pl.rycerz.wpisnik.devicetest

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

class CheckActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "devicetest" })
    }
}
