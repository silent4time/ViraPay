package ir.virapay.app

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * Cards are an independent list. Shops tick the cards they use (up to 10), and one card
 * can be linked to several shops. The same 16-digit number is still stored only once.
 */
class CardsActivity : BaseActivity() {

    private lateinit var llList: LinearLayout
    private lateinit var tvEmpty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cards)
        setupTopBar(R.string.cards_title)
        llList = findViewById(R.id.llList)
        tvEmpty = findViewById(R.id.tvEmpty)
        findViewById<MaterialButton>(R.id.btnAdd).setOnClickListener {
            when {
                Store.bots(this).isEmpty() -> toast(R.string.need_bot_first)
                Store.cards(this).size >= LicenseManager.maxCards(this) -> toast(R.string.limit_cards)
                else -> showCardDialog(null)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val cards = Store.cards(this)
        val bots = Store.bots(this)
        tvEmpty.visibility = if (cards.isEmpty()) View.VISIBLE else View.GONE
        llList.removeAllViews()
        for (card in cards) {
            val v = LayoutInflater.from(this).inflate(R.layout.item_card, llList, false)
            val bank = if (card.bankOverride.isNotBlank()) {
                BankCardHelper.detect(card.bankOverride, card.number)
            } else {
                BankCardHelper.detect(card.sender, card.number)
            }
            val face = v.findViewById<View>(R.id.cardFace)
            face.background = GradientDrawable().apply {
                setColor(bank.color)
                cornerRadius = 18f * resources.displayMetrics.density
            }
            v.findViewById<TextView>(R.id.tvCardNumber).apply {
                text = card.grouped()
                textDirection = View.TEXT_DIRECTION_LTR
                layoutDirection = View.LAYOUT_DIRECTION_LTR
            }
            v.findViewById<TextView>(R.id.tvHolder).text = card.holder
            v.findViewById<TextView>(R.id.tvBank).text = bank.name
            val shops = Links.shopsOf(card.id, bots)
            v.findViewById<TextView>(R.id.tvShops).text = if (shops.isEmpty()) {
                getString(R.string.card_shops_none)
            } else {
                getString(R.string.card_shops_line, shops.joinToString("، ") { it.displayLabel() })
            }
            v.setOnClickListener { showCardDialog(card) }
            v.findViewById<View>(R.id.btnDelete).setOnClickListener { confirmDelete(card) }
            v.setOnLongClickListener { confirmDelete(card); true }
            llList.addView(v)
        }
        Fonts.apply(llList)
    }

    private fun confirmDelete(card: Card) {
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_card_title)
            .setMessage(getString(R.string.delete_card_message, card.number.takeLast(4)))
            .setPositiveButton(R.string.delete) { _, _ ->
                Store.deleteCard(this, card.id)
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        showWithFont(dialog)
    }

    private fun showCardDialog(existing: Card?) {
        val bots = Store.bots(this)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_card, null)
        val tilNumber = view.findViewById<TextInputLayout>(R.id.tilCardNumber)
        val tilAccount = view.findViewById<TextInputLayout>(R.id.tilAccountLast4)
        val tilHolder = view.findViewById<TextInputLayout>(R.id.tilHolder)
        val tilSender = view.findViewById<TextInputLayout>(R.id.tilSender)
        val tilSample = view.findViewById<TextInputLayout>(R.id.tilSample)
        val etNumber = view.findViewById<TextInputEditText>(R.id.etCardNumber)
        val etAccount = view.findViewById<TextInputEditText>(R.id.etAccountLast4)
        val etHolder = view.findViewById<TextInputEditText>(R.id.etHolder)
        val etSender = view.findViewById<TextInputEditText>(R.id.etSender)
        val etSample = view.findViewById<TextInputEditText>(R.id.etSample)
        val actBank = view.findViewById<MaterialAutoCompleteTextView>(R.id.actBank)
        val tvShops = view.findViewById<TextView>(R.id.tvCardShops)
        val auto = getString(R.string.card_bank_auto)
        val bankNames = listOf(auto) + BankCardHelper.names()
        actBank.setAdapter(ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, bankNames))
        val shops = if (existing == null) emptyList() else Links.shopsOf(existing.id, bots)
        tvShops.text = if (shops.isEmpty()) getString(R.string.card_shops_none)
            else getString(R.string.card_shops_line, shops.joinToString("، ") { it.displayLabel() })
        if (existing != null) {
            etNumber.setText(existing.number)
            etAccount.setText(existing.accountNumber)
            etHolder.setText(existing.holder)
            etSender.setText(existing.sender)
            etSample.setText(existing.sampleSms)
            val bank = existing.bankOverride.ifBlank { auto }
            actBank.setText(if (bank in bankNames) bank else auto, false)
        } else {
            actBank.setText(auto, false)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) R.string.add_card else R.string.edit_card)
            .setView(view)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                listOf(tilNumber, tilAccount, tilHolder, tilSender, tilSample).forEach { it.error = null }

                val number = Digits.normalize(etNumber.text?.toString().orEmpty()).filter { it in '0'..'9' }
                val account = etAccount.text?.toString().orEmpty().trim()
                val holder = etHolder.text?.toString().orEmpty().trim()
                val sender = etSender.text?.toString().orEmpty().trim()
                val sample = etSample.text?.toString().orEmpty().trim()
                val bankPick = actBank.text?.toString().orEmpty().trim()
                val bankOverride = if (bankPick.isBlank() || bankPick == getString(R.string.card_bank_auto)) "" else bankPick

                var ok = true
                if (number.length != 16) {
                    tilNumber.error = getString(R.string.err_card_number); ok = false
                } else if (Store.cards(this).any { it.id != existing?.id && it.number == number }) {
                    tilNumber.error = getString(R.string.err_card_duplicate); ok = false
                }
                if (!CardDigits.isAccountFormat(account)) {
                    tilAccount.error = getString(R.string.err_card_account); ok = false
                } else if (account.isNotEmpty() &&
                    CardDigits.conflicts(Store.cards(this).filter { it.id != existing?.id }, sender, account)
                ) {
                    tilAccount.error = getString(R.string.err_card_account_dup); ok = false
                }
                if (holder.isEmpty()) {
                    tilHolder.error = getString(R.string.err_card_holder); ok = false
                }
                if (sender.isEmpty()) {
                    tilSender.error = getString(R.string.err_card_sender); ok = false
                }
                if (!Regex("\\d[\\d,٬]{3,}").containsMatchIn(Digits.normalize(sample))) {
                    tilSample.error = getString(R.string.err_card_sample); ok = false
                }
                if (!ok) return@setOnClickListener

                Store.upsertCard(
                    this,
                    Card(
                        existing?.id ?: Card.newId(), number, holder, sample, sender,
                        existing?.botRef ?: "", account, bankOverride
                    )
                )
                dialog.dismiss()
                render()
            }
        }
        showWithFont(dialog)
    }

    private fun fontAdapter(items: List<String>): ArrayAdapter<String> {
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                Fonts.apply(v)
                return v
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent)
                Fonts.apply(v)
                return v
            }
        }
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        return adapter
    }
}
