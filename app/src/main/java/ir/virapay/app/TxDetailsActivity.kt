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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.NumberFormat
import java.util.Locale

class TxDetailsActivity : BaseActivity() {

    override val requiresUnlock: Boolean = false

    private lateinit var rv: RecyclerView
    private lateinit var spinner: Spinner
    private val adapter = TxAdapter { confirmDelete(it) }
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

    private fun confirmDelete(tx: Tx) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.tx_delete_title)
            .setMessage(R.string.tx_delete_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                Stats.remove(this, tx)
                allTx = Stats.all(this).reversed()
                applyPageSize()
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        showWithFont(dialog)
    }

    private fun applyPageSize() {
        val size = pageSizes[spinner.selectedItemPosition]
        adapter.submit(allTx.take(size))
    }

    private class TxAdapter(private val onDelete: (Tx) -> Unit) : RecyclerView.Adapter<TxAdapter.VH>() {
        private val items = mutableListOf<Tx>()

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
            val date = Jalali.format(tx.time)
            val last4 = Digits.only(tx.card).takeLast(4)
            holder.card.text = if (last4.length == 4) "•••• $last4" else ""
            holder.card.visibility = if (last4.length == 4) View.VISIBLE else View.GONE
            holder.shop.text = tx.bot
            holder.source.text = "مرجع: ${tx.source.ifBlank { "—" }}"
            holder.bank.text = "بانک: ${tx.bank.ifBlank { "—" }}"
            holder.date.text = date
            holder.user.text = "کاربر: ${tx.userId.ifBlank { "—" }}"
            val ctx = holder.itemView.context
            val status = TxStatus.effective(tx, System.currentTimeMillis())
            val (label, color) = when (status) {
                TxStatus.CONFIRMED -> R.string.tx_status_confirmed to R.color.vp_success
                TxStatus.LEGACY_OK -> R.string.tx_status_legacy_ok to R.color.vp_success
                TxStatus.NO_MATCH -> R.string.tx_status_no_match to R.color.vp_gold
                TxStatus.REVIEW -> R.string.tx_status_review to R.color.vp_gold
                TxStatus.SENT -> R.string.tx_status_sent to R.color.vp_text_secondary
                TxStatus.EXPIRED -> R.string.tx_status_expired to R.color.vp_error
                else -> R.string.tx_status_failed to R.color.vp_error
            }
            holder.status.setText(label)
            holder.status.setTextColor(ContextCompat.getColor(ctx, color))
            holder.amount.text = ctx.getString(R.string.tx_amount, NumberFormat.getInstance(Locale("fa")).format(tx.rial))
            holder.detail.text = tx.detail
            holder.detail.visibility = if (tx.detail.isBlank()) View.GONE else View.VISIBLE
            holder.delete.setOnClickListener { onDelete(tx) }
            Fonts.apply(holder.itemView)
        }

        override fun getItemCount() = items.size

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val card: TextView = v.findViewById(R.id.tvCard)
            val shop: TextView = v.findViewById(R.id.tvShop)
            val status: TextView = v.findViewById(R.id.tvStatus)
            val source: TextView = v.findViewById(R.id.tvSource)
            val bank: TextView = v.findViewById(R.id.tvBank)
            val date: TextView = v.findViewById(R.id.tvDate)
            val user: TextView = v.findViewById(R.id.tvUser)
            val amount: TextView = v.findViewById(R.id.tvAmount)
            val detail: TextView = v.findViewById(R.id.tvDetail)
            val delete: TextView = v.findViewById(R.id.tvDelete)
        }
    }
}
