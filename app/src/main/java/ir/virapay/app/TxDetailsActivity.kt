package ir.virapay.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TxDetailsActivity : BaseActivity() {

    override val requiresUnlock: Boolean = false

    private lateinit var rv: RecyclerView
    private lateinit var spinner: Spinner
    private val adapter = TxAdapter()
    private val pageSizes = listOf(10, 20, 30, 50, 100)
    private var allTx: List<Tx> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tx_details)

        findViewById<TextView>(R.id.tvTitle).text = "جزئیات تراکنش‌ها"
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        rv = findViewById(R.id.rvTx)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        spinner = findViewById(R.id.spPageSize)
        val labels = pageSizes.map { it.toString() }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        spinner.setSelection(1) // default 20

        allTx = Stats.all(this).reversed()
        applyPageSize()

        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                applyPageSize()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
    }

    private fun applyPageSize() {
        val size = pageSizes[spinner.selectedItemPosition]
        adapter.submit(allTx.take(size))
    }

    private class TxAdapter : RecyclerView.Adapter<TxAdapter.VH>() {
        private val items = mutableListOf<Tx>()
        private val fmt = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault())

        fun submit(list: List<Tx>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_tx_row, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val tx = items[position]
            val date = fmt.format(Date(tx.time))
            holder.shop.text = tx.bot
            holder.source.text = "مرجع: ${tx.source.ifBlank { "—" }}"
            holder.bank.text = "بانک: ${tx.bank.ifBlank { "—" }}"
            holder.date.text = date
            holder.user.text = "کاربر: ${tx.userId.ifBlank { "—" }}"
            holder.status.text = if (tx.ok) "موفق" else "ناموفق"
            holder.status.setTextColor(
                ContextCompat.getColor(
                    holder.itemView.context,
                    if (tx.ok) R.color.vp_success else R.color.vp_error
                )
            )
        }

        override fun getItemCount() = items.size

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val shop: TextView = v.findViewById(R.id.tvShop)
            val status: TextView = v.findViewById(R.id.tvStatus)
            val source: TextView = v.findViewById(R.id.tvSource)
            val bank: TextView = v.findViewById(R.id.tvBank)
            val date: TextView = v.findViewById(R.id.tvDate)
            val user: TextView = v.findViewById(R.id.tvUser)
        }
    }
}
