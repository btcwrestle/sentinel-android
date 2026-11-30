package com.samourai.sentinel.ui.collectionDetails.send

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.samourai.sentinel.R
import com.samourai.sentinel.data.PubKeyCollection
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SyncRoundSignal
import com.samourai.sentinel.core.SyncState
import com.samourai.sentinel.core.SyncStateBus
import com.samourai.sentinel.core.isSyncInFlight
import com.samourai.sentinel.data.db.dao.UtxoDao
import com.samourai.sentinel.data.repository.PubSyncHealth
import com.samourai.wallet.psbt.PSBT
import org.bouncycastle.util.encoders.Hex
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SuggestedFee
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.util.BalanceDisplayFormatter
import com.samourai.sentinel.util.FormatsUtil
import com.samourai.sentinel.util.UtxoMetaUtil
import com.samourai.sentinel.data.db.dao.TxDao
import com.samourai.sentinel.data.repository.LabelRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber
import java.math.BigInteger
import java.text.NumberFormat
import java.util.Locale
import kotlin.collections.set

class SendViewModel : ViewModel() {

    private val utxos: ArrayList<Utxo> = arrayListOf()
    private val selectedUtxos: ArrayList<Utxo> = arrayListOf()
    private var address: String = ""
    /** #612: whole sats, never a Double. */
    private var amountSats: Long = 0L
    private var enteredAmountSats: Long = 0L

    /**
     * #612: set by tapping the available total, cleared by any edit of the
     * amount and by an account change. While set, compose spends every
     * spendable coin it is given to one output and ignores [amountSats].
     */
    private var spendAll = false

    /**
     * #612: what a spend-all actually sends (the coins' total minus the
     * miner fee), so the BTC field can show it. Null when the last compose
     * was not a spend-all or did not succeed.
     */
    private val _spendAllSentSats = MutableLiveData<Long?>(null)
    val spendAllSentSats: LiveData<Long?> = _spendAllSentSats
    var job: Job? = null
    private var selectedFee = 0L

    /**
     * #635: the send screen's destination. External is the typed or
     * pasted string (the only kind before #635); Own is one of our own
     * collections with a guaranteed-fresh receive address, verified by
     * re-derivation before any compose.
     */
    @Volatile
    private var destination: Destination = Destination.External("")
    private var ownDestinationJob: Job? = null
    private var destinationGeneration = 0

    /**
     * #77: set while the custom fee field holds no usable rate. Composing
     * must stop then: the last good rate is still in FeeUtil, and building
     * a PSBT with it would not be the fee the user is looking at.
     */
    private var feeInvalid = false
    private var transactionComposer = TransactionComposer()
    private val utxoDao: UtxoDao by inject(UtxoDao::class.java)
    private val txDao: TxDao by inject(TxDao::class.java)
    private val labelRepository: LabelRepository by inject(LabelRepository::class.java)
    /**
     * #643: the miner fee readout follows the wallet's display selection;
     * street mode masks it like every other amount on the send screen.
     */
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    /**
     * #644: the in-flight write from the last compose tap's label,
     * if any. [buildTxDiagram] joins it before reading labels, so a
     * diagram named on the same tap never races its own write.
     */
    private var labelWriteJob: Job? = null

    private var receivers: HashMap<String, BigInteger> = hashMapOf()

    private val _psbt = MutableLiveData("")
    val psbtLive: LiveData<String> = _psbt

    /**
     * #635: the pre-QR transaction diagram for the reviewed snapshot.
     * Null when there is no review, or the snapshot did not parse
     * into one.
     */
    private val _txDiagram = MutableLiveData<TxDiagram?>(null)
    internal val txDiagram: LiveData<TxDiagram?> = _txDiagram

    /**
     * #635: bumped on every diagram build and every clear, so a build
     * for a superseded snapshot never paints over a newer one - the
     * same generation discipline as [spendGeneration].
     */
    private var diagramGeneration = 0

    /**
     * #635: the fresh-destination verdict for the screen to say out
     * loud - confirmed or refused. Null once consumed.
     */
    private val _destinationNotice = MutableLiveData<Int?>(null)
    val destinationNotice: LiveData<Int?> = _destinationNotice

    /**
     * #646 leg 4: the index the confirmed walk landed on - the notice's
     * number. Null with any other verdict, so the screen only names it
     * on a confirmed one.
     */
    private var destinationWalkedIndex: Int? = null

    /** #646 leg 4: the index the last confirmed walk landed on, or null. */
    fun destinationWalkIndex(): Int? = destinationWalkedIndex

    /**
     * #566: the PSBT the user reviewed, captured once at [makeTx].
     * QR, text, and both file exports read this. None of them re-read
     * the composer, which [prepareSpend] rebuilds on resume and on
     * every coin-set update.
     */
    private var reviewedPsbt: ReviewedPsbt? = null

    /**
     * #566: why [makeTx] refused to open the review. Consumed by the
     * screen so the message is shown once.
     */
    private var snapshotError: PsbtSnapshotError? = null

    /**
     * #566: a reviewed input was spent or frozen. The value is the
     * string the screen shows as it closes the review. Null when the
     * review still holds.
     */
    private val _freshReview = MutableLiveData<Int?>(null)
    val freshReview: LiveData<Int?> = _freshReview

    private val _minerFee = MutableLiveData("")
    val minerFee: LiveData<String> = _minerFee

    private val _validSpend = MutableLiveData(false)
    val validSpend: LiveData<Boolean> = _validSpend

    /**
     * #669/#685: true while selection validation runs, or while the
     * Compose-tap work does - makeTx, the diagram build, the QR
     * frames (#685, #706). Opened where the compose window opens
     * and at the tap; closed on every verdict - a refusal through
     * [block], a landed verdict on the publish, a dead job in the
     * outer catch, the review opening, the tap refusing or Back
     * cancelling it (#685, #706). Back out of the screen cancels
     * the job outright, so the flag lives and dies with the screen.
     */
    private val _composing = MutableLiveData(false)
    val composing: LiveData<Boolean> = _composing

    /**
     * #294: why composing is not possible, so the screen can say so.
     *
     * validSpend on its own only greys the button out. Every reason was
     * computed here and then discarded, leaving the user to guess whether the
     * address was wrong, on the wrong network, or simply more than they hold.
     * Published separately so existing observers of validSpend are unaffected.
     */
    enum class SpendBlocker {
        NONE,
        NO_ADDRESS,
        INVALID_ADDRESS,
        WRONG_NETWORK,
        NO_AMOUNT,
        NO_FUNDS,
        INSUFFICIENT_FUNDS,
        CANNOT_COMPOSE,
        /**
         * The destination is this wallet's change address. The composer
         * refused the spend so the payment would not be overwritten;
         * the screen names that instead of the generic compose error.
         */
        CHANGE_IS_DESTINATION,
        /**
         * #702: no Dojo is paired, so there is no honest input set to
         * compose from - the table only mirrors the last sync against
         * the previous pairing. Composing would throw ApiNotConfigured
         * out of getAPIUrl, which the compose wall flattened into the
         * vague cannot-compose refusal; this names the Dojo. Trying again
         * cannot succeed until a Dojo is paired (#612), so no Retry.
         */
        NO_DOJO,
        /** #190: the pinned coins do not cover the amount plus the fee. */
        SELECTION_INSUFFICIENT,
        /** #190: a pinned coin has been marked do-not-spend since it was pinned. */
        SELECTION_BLOCKED,
        /** #190: a pinned coin is no longer unspent (spent, or gone after a sync). */
        SELECTION_MISSING,
        /**
         * #77: the custom fee field holds no usable rate (empty, not a
         * number, or out of range). The field says which.
         */
        INVALID_FEE,
        /**
         * #635: an own-collection destination whose fresh address has
         * not been re-derived and matched (walk exhausted, derivation
         * mismatch, or a walk still in flight).
         */
        DESTINATION_UNVERIFIED,
        /**
         * #612: the Dojo answered, but an input's previous transaction did
         * not verify. The screen offers Retry.
         */
        PREV_TX_UNVERIFIED,
        /**
         * #612: the Dojo could not be reached, or would not serve the
         * previous transactions (a login the refresh could not renew, a
         * server error). The screen offers Retry.
         */
        DOJO_UNREACHABLE,
        /**
         * #612: a compose is running. Set when the job starts, so a stale
         * reason from the last compose is cleared and the screen can say
         * it is still working (the prev-tx fetches take a few seconds per
         * coin over Tor).
         */
        COMPOSING;

        /** #612: a failure that trying again can fix, so the screen offers Retry. */
        val canRetry: Boolean get() = this == PREV_TX_UNVERIFIED || this == DOJO_UNREACHABLE
    }

    /** #566: [makeTx] did not take a snapshot. */
    enum class PsbtSnapshotError {
        /** A compose is still running, or the previous one is no longer valid. */
        REBUILD_IN_FLIGHT,
        /** The composer held no bytes, or they do not parse as a PSBT. */
        UNUSABLE,
    }

    private val _spendBlocker = MutableLiveData(SpendBlocker.NO_ADDRESS)
    val spendBlocker: LiveData<SpendBlocker> = _spendBlocker

    /**
     * #612: the Total available amount figure, taken from the same coin
     * list compose spends: this account's UTXO rows, without coins of an
     * XPUB whose last sync failed and without do-not-spend coins.
     *
     * It used to be published only while an XPUB was hidden, and the
     * screen otherwise showed the synced PubKeyModel balances minus the
     * stored do-not-spend amounts. A sync writes those balances key by
     * key before it saves the UTXO rows, and a mark on a coin that has
     * since been spent kept subtracting its stored amount, so the figure
     * and the coins disagreed. A do-not-spend mark only counts here while
     * its coin is still in the pool.
     *
     * Null until this account's coins have loaded.
     */
    private val _selectableSpendable = MutableLiveData<Long?>(null)
    val selectableSpendable: LiveData<Long?> = _selectableSpendable

    private val _unsyncedXpubNote = MutableLiveData<String?>(null)
    val unsyncedXpubNote: LiveData<String?> = _unsyncedXpubNote

    /**
     * #702/#704: the neutral advisory, shown only while a sync round
     * has a pool-derived verdict held. A string resource id; null once
     * an honest verdict lands. Same shape as freshReview.
     */
    private val _roundNotice = MutableLiveData<Int?>(null)
    val roundNotice: LiveData<Int?> = _roundNotice

    private var lastRawUtxos: List<Utxo> = emptyList()

    /**
     * #679/#704: a verdict is being held because the pool was read
     * mid-round - a Missing selection, a quieted pool verdict, or a
     * held success. Cleared at the top of every prepareSpend. The bus
     * observer re-renders when the round ends - a failed round
     * rewrites nothing, so the dao may never re-emit.
     */
    private var verdictHeld = false

    /**
     * #679: the sync round ended - a held verdict re-renders against the
     * last committed pool, whatever it now says. The terminal states and
     * Idle alike: only a live round holds a verdict back. observeForever
     * off the main thread is safe - every bus post is a postValue.
     * Removed in onCleared.
     */
    private val syncStateObserver = Observer<SyncState> { state ->
        if (!isSyncInFlight(state) && verdictHeld) {
            verdictHeld = false
            prepareSpend()
        }
    }

    /** #612: the XPUBs hidden by the last [applySelectableUtxos]. */
    private var lastHiddenPubs: Set<String> = emptySet()

    private fun block(reason: SpendBlocker): Boolean {
        // #702: no alarm while the roll call is still running - a
        // cannot-compose judged a UTXO pool the round is rewriting.
        // The neutral note says so instead; the round's own table
        // writes re-run prepareSpend and land the honest verdict.
        if (shouldBeQuiet(reason, SyncRoundSignal.isRoundInFlight)) {
            // #704: arm the hold - a failed round rewrites nothing, so
            // the dao may never re-emit; without the arm this advisory
            // would hang past the round's end.
            verdictHeld = true
            _validSpend.postValue(false)
            _minerFee.postValue("")
            _roundNotice.postValue(R.string.send_syncing_input_note)
            return false
        }
        _roundNotice.postValue(null)
        _spendBlocker.postValue(reason)
        _validSpend.postValue(false)
        // #294: a figure computed from input we have just rejected is worse
        // than none - the fee kept reading 0.00000850 BTC next to a disabled
        // button on an amount the wallet could not cover.
        if (reason != SpendBlocker.NONE) {
            _minerFee.postValue("")
        }
        // #669: a refusal is a verdict - the compose window is over.
        // COMPOSING is the opposite: it opens the window (#612).
        if (reason != SpendBlocker.COMPOSING) _composing.postValue(false)
        return false
    }

    /**
     * #190: the outpoints ("txid:vout") the user pinned in the coin picker.
     * Empty means automatic selection, which stays the default. Cleared when
     * the account being spent from changes, since a pin is only meaningful
     * against that account's coins.
     */
    private val _pinnedOutpoints = MutableLiveData<Set<String>>(emptySet())
    val pinnedOutpoints: LiveData<Set<String>> = _pinnedOutpoints

    /** #190: the utxoDao LiveData currently observed, so a switch can detach it. */
    private var utxoSource: LiveData<List<Utxo>>? = null

    /** #190: the candidate pool the picker lists - the current account's coins. */
    private val _utxoPool = MutableLiveData<List<Utxo>>(emptyList())
    val utxoPool: LiveData<List<Utxo>> = _utxoPool

    /**
     * #190: total of the pinned coins, or null while selection is automatic
     * (or the pin no longer resolves). The send screen shows it in place of
     * the account's spendable balance, and "spend all" spends it.
     */
    private val _pinnedTotal = MutableLiveData<Long?>(null)
    val pinnedTotal: LiveData<Long?> = _pinnedTotal

    /**
     * #190: pins exactly [outpoints] as the input set. Any key that does not
     * resolve to a spendable coin in the current pool is refused here, before
     * it can reach compose; the picker already disables do-not-spend rows,
     * so a refusal means the pool moved under it.
     *
     * @return false (nothing changed) if the selection was refused.
     */
    fun setPinnedSelection(outpoints: Set<String>): Boolean {
        val resolution = CoinSelection.resolve(outpoints, utxos) { UtxoMetaUtil.has(it) }
        // #679: mid-round a Missing resolution is the half-written pool, not
        // a refused pin - the rows the user ticked existed. Admit the pin;
        // prepareSpend holds the verdict until the round ends. A Blocked
        // coin (frozen since pinned) is refused as always.
        if (resolution is CoinSelection.Resolution.Blocked) {
            return false
        }
        if (resolution is CoinSelection.Resolution.Missing &&
            !isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)
        ) {
            return false
        }
        _pinnedOutpoints.value = outpoints.toSet()
        prepareSpend()
        return true
    }

    /**
     * #612: whether "Use automatic selection" has anything to do. With no
     * coins pinned, selection is already automatic and [clearPinnedSelection]
     * changes nothing, so the picker disables the button instead of showing
     * a tap that looks like it might help.
     */
    val canClearPinnedSelection: Boolean
        get() = !_pinnedOutpoints.value.isNullOrEmpty()

    /** #190: back to automatic selection. */
    fun clearPinnedSelection() {
        if (_pinnedOutpoints.value.isNullOrEmpty()) return
        _pinnedOutpoints.value = emptySet()
        prepareSpend()
    }

    /** Spendable total, excluding anything marked do-not-spend. */
    private fun spendableSats(): Long = spendableTotal(utxos) { UtxoMetaUtil.has(it) }


    init {
        // #612: the composer still announces each fee on this channel. The
        // figure is published with the compose verdict instead (see
        // prepareSpend), so a compose that a newer one replaced cannot
        // paint its fee. Draining keeps the composer from waiting here.
        viewModelScope.launch {
            for (ignored in transactionComposer.getMinerFee()) Unit
        }
        // #679: hold-and-re-render rides the bus, not the dao - a failed
        // round rewrites nothing, so this is the only end-of-round notice.
        SyncStateBus.syncState.observeForever(syncStateObserver)
    }

    /**
     * #702: whether a Dojo is paired. A seam so the compose tests, which
     * serve prev-txs from a fake Dojo with no pairing payload, can say so.
     */
    internal var dojoPaired: () -> Boolean = { SentinelState.isDojoEnabled() }

    // #643: the fee follows the wallet's display selection through the one
    // formatter door - street mode masks it with the rest of the screen.
    private fun formatFee(sats: Long): String =
        BalanceDisplayFormatter.formatForDisplay(
            sats, prefsUtil.balanceDisplayMode, prefsUtil.streetMode == true
        )

    fun setPublicKey(
        pubKeyModel: PubKeyModel,
        lifecycleOwner: LifecycleOwner,
        mCollection: PubKeyCollection
    ) {
        // #566: a review belongs to the account it was composed against.
        clearReviewedPsbt()
        // #635: a destination belongs to the account it was selected
        // against - an in-flight walk for another collection is dead.
        ownDestinationJob?.cancel()
        destinationGeneration++
        destination = Destination.External("")
        // #190: a pin belongs to the account it was made against.
        _pinnedOutpoints.value = emptySet()
        // #612: "spend all" was a tap on the other account's total. The
        // figure in the field stays as a typed amount.
        dropSpendAll()
        _pinnedTotal.value = null
        // #612: the figure belongs to the account whose coins it sums.
        _selectableSpendable.value = null
        lastRawUtxos = emptyList()
        lastHiddenPubs = emptySet()
        // #190: each account switch used to add another observer and leave
        // the previous account's attached, so its next emission replaced the
        // pool with the wrong account's coins - which the picker now lists.
        utxoSource?.removeObserver(utxoObserver)
        val source: LiveData<List<Utxo>>
        if (mCollection.isImportFromWallet && pubKeyModel.label.equals("Deposit")) {
            transactionComposer.setPubKey(listOf(
                getPubKeyModelByLabel("Deposit BIP84", mCollection),
                getPubKeyModelByLabel("Deposit BIP49", mCollection),
                getPubKeyModelByLabel("Deposit BIP44", mCollection)
            ))
            source = utxoDao.getUTXObyPubKeys(listOf(
                getPubKeyModelByLabel("Deposit BIP84", mCollection).pubKey,
                getPubKeyModelByLabel("Deposit BIP49", mCollection).pubKey,
                getPubKeyModelByLabel("Deposit BIP44", mCollection).pubKey
            ))
        } else {
            transactionComposer.setPubKey(listOf(pubKeyModel))
            source = utxoDao.getUtxoWithPubKey(pubKeyModel.pubKey)
        }
        utxoSource = source
        source.observe(lifecycleOwner, utxoObserver)
    }

    private fun getPubKeyModelByLabel(label: String, mCollection: PubKeyCollection): PubKeyModel {
        mCollection.pubs?.forEach {
            if (it.label == label)
                return it
        }
        return mCollection.pubs[0]
    }

    /**
     * #190: bumped on every prepareSpend (main thread). A compose job only
     * publishes its verdict while it is still the latest one, so a slower
     * compose for an older input set can neither re-enable the button nor
     * overwrite a newer blocker. A cancelled job used to land in the
     * Exception wall below and flash CANNOT_COMPOSE for the same reason.
     */
    private var spendGeneration = 0

    private fun prepareSpend(): Boolean {
        selectedUtxos.clear()
        val generation = ++spendGeneration
        // #679: every fresh verdict starts un-held; the Missing arm below
        // re-arms the flag when the round is still in flight.
        verdictHeld = false

        // #190: resolve the pin against the pool as it is now. Done before
        // the address/amount checks so the picker's total stays current
        // while the user is still typing.
        val selection = CoinSelection.resolve(
            _pinnedOutpoints.value ?: emptySet(),
            utxos
        ) { UtxoMetaUtil.has(it) }
        _pinnedTotal.postValue((selection as? CoinSelection.Resolution.Pinned)?.totalSats)

        if (address.isBlank() || address.isEmpty()) {
            return block(SpendBlocker.NO_ADDRESS)
        }
        // #294: the address was previously only judged inside compose(), which
        // reports one undifferentiated failure. Check it here so the three
        // cases the user can actually act on are told apart.
        if (!FormatsUtil.isValidBitcoinAddress(address)) {
            return block(SpendBlocker.INVALID_ADDRESS)
        }
        if (isWrongNetworkAddress(address)) {
            return block(SpendBlocker.WRONG_NETWORK)
        }

        amountSats = enteredAmountSats
        val spendAll = this.spendAll

        if (!spendAll && amountSats <= 0L) {
            return block(SpendBlocker.NO_AMOUNT)
        }

        // #702: no Dojo paired, no honest input set - the table only
        // mirrors the last sync against the previous pairing, and compose
        // would throw ApiNotConfigured out of getAPIUrl anyway. Before
        // NO_FUNDS: an unpaired wallet's empty-looking pool is stale by
        // definition, so "no spendable coins" would be a guess.
        if (!dojoPaired()) {
            return block(SpendBlocker.NO_DOJO)
        }

        if (utxos.isEmpty()) {
            return block(SpendBlocker.NO_FUNDS)
        }
        if (spendAll && spendableSats() <= 0L) {
            return block(SpendBlocker.NO_FUNDS)
        }
        // Checked before composing so "more than you hold" is distinguishable
        // from a compose that failed for any other reason. The fee is not
        // known yet, so this does not catch an amount that only fails once the
        // fee is added; compose() still reports that as CANNOT_COMPOSE.
        if (!spendAll && amountSats > spendableSats()) {
            return block(SpendBlocker.INSUFFICIENT_FUNDS)
        }
        if (feeInvalid) {
            return block(SpendBlocker.INVALID_FEE)
        }
        // #635: an own-collection destination composes only once its
        // fresh address has been re-derived and matched byte for byte.
        // Anything less refuses here, loudly - never a silent fallback
        // to the raw string.
        val ownDestination = destination as? Destination.Own
        if (ownDestination != null && !ownDestination.verified) {
            return block(SpendBlocker.DESTINATION_UNVERIFIED)
        }
        // #190: an explicit selection that no longer holds, or cannot cover
        // the amount, is reported - never composed around. A coin frozen
        // after it was pinned is the hard do-not-spend strip; it fails the
        // selection rather than silently composing the remainder.
        val explicitInputs: List<Utxo>? = when (selection) {
            is CoinSelection.Resolution.Auto -> null
            is CoinSelection.Resolution.Blocked -> return block(SpendBlocker.SELECTION_BLOCKED)
            is CoinSelection.Resolution.Missing -> {
                // #679: a pool read mid-round is half-written - the coin may
                // only be un-refetched. Hold the verdict until the round
                // ends: the button greys out, silently - no error while a
                // round is in flight. The bus observer re-renders.
                if (isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)) {
                    verdictHeld = true
                    _validSpend.postValue(false)
                    _minerFee.postValue("")
                    _composing.postValue(false)
                    return false
                }
                return block(SpendBlocker.SELECTION_MISSING)
            }
            is CoinSelection.Resolution.Pinned -> {
                if (!spendAll && amountSats > selection.totalSats) {
                    return block(SpendBlocker.SELECTION_INSUFFICIENT)
                }
                selection.utxos
            }
        }
        job?.let {
            if (it.isActive) {
                it.cancel()
            }
        }
        // #190: the PSBT held by the composer belongs to the previous input
        // set until this compose finishes; makeTx must not hand it out.
        _validSpend.value = false
        // #612: say it is working, clear the last reason, and hide the fee
        // until this compose has one. #669: the compose window is open - the
        // bar above the button says so (block leaves it up for COMPOSING).
        _composing.value = true
        block(SpendBlocker.COMPOSING)
        job = viewModelScope.launch(Dispatchers.Default) {
            try {
                receivers = HashMap()
                receivers[address] = BigInteger.valueOf(amountSats)
                try {
                    val isValid = transactionComposer.compose(
                        inputAddress = address,
                        inputAmountSats = amountSats,
                        inputFee = selectedFee,
                        inputUtxos = ArrayList<Utxo>(
                            utxosSelectableForSend(explicitInputs ?: utxos)
                                .filter { utxo -> !UtxoMetaUtil.has(utxo) }
                        ),
                        explicitSelection = explicitInputs != null,
                        spendAll = spendAll
                    )
                    val sent = transactionComposer.getComposedAmountSats()
                    val fee = transactionComposer.getComposedFeeSats()
                    withContext(Dispatchers.Main) {
                        if (generation != spendGeneration) return@withContext
                        // #669: the verdict landed - close the window.
                        _composing.postValue(false)
                        // #704: the success post is a pool-derived
                        // verdict too, so it is held with the refusals
                        // while a round runs - or the ready flash
                        // flickers against every half-written snapshot
                        // the round re-emits. The bus observer re-renders
                        // when the round ends.
                        if (SyncRoundSignal.isRoundInFlight) {
                            verdictHeld = true
                            _validSpend.postValue(false)
                            _minerFee.postValue("")
                            _roundNotice.postValue(R.string.send_syncing_input_note)
                            return@withContext
                        }
                        _roundNotice.postValue(null)
                        _spendAllSentSats.value = if (isValid && spendAll) sent else null
                        // #612: the field now shows what the spend-all sends,
                        // so that is the amount if spend-all is dropped.
                        if (isValid && spendAll && sent != null) enteredAmountSats = sent
                        _minerFee.postValue(if (isValid && fee != null) formatFee(fee) else "")
                        _validSpend.postValue(isValid)
                        if (isValid) {
                            _spendBlocker.postValue(SpendBlocker.NONE)
                        } else {
                            _spendBlocker.postValue(SpendBlocker.CANNOT_COMPOSE)
                        }
                    }
                } catch (e: TransactionComposer.ChangeIsDestinationException) {
                    Timber.i(e.message)
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(SpendBlocker.CHANGE_IS_DESTINATION)
                    }
                } catch (e: TransactionComposer.InsufficientSelectionException) {
                    // #190: the pinned coins cover the amount but not the fee.
                    Timber.i(e.message)
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(SpendBlocker.SELECTION_INSUFFICIENT)
                    }
                } catch (e: TransactionComposer.PrevTxException) {
                    // #612: was the generic CANNOT_COMPOSE. Say which, and
                    // let the user retry instead of waiting for a sync to
                    // happen to recompose.
                    Timber.i("Compose stopped: previous transaction not verified")
                    val reason = if (e.dojoUnreachable) {
                        SpendBlocker.DOJO_UNREACHABLE
                    } else {
                        SpendBlocker.PREV_TX_UNVERIFIED
                    }
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(reason)
                    }
                } catch (e: com.samourai.sentinel.api.ApiService.ApiNotConfigured) {
                    // #125: compose() reaches getTxHex (:351/:375) -> buildClient ->
                    // getAPIUrl, throwing this on an unpaired install. Throwable, so the
                    // Exception wall below is blind and viewModelScope has no CEH: the
                    // throw would have escaped the compose job from the send screen. Same
                    // degrade as :132-136. FQN deliberate: this file has no ApiService
                    // import; simple-name cleanup may follow.
                    // #612: no Dojo is paired, so Retry cannot succeed.
                    Timber.e(e, "Compose aborted: no API endpoint configured")
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(SpendBlocker.NO_DOJO)
                    }
                } catch (e: CancellationException) {
                    // A cancelled compose is superseded, not failed: no
                    // blocker, no log. The newer compose owns the verdict.
                    throw e
                } catch (e: Exception) {
                    viewModelScope.launch(Dispatchers.Main) {
                        if (generation == spendGeneration) block(SpendBlocker.CANNOT_COMPOSE)
                    }
                    Timber.e(e, "Compose failed")
                }
            } catch (ex: TransactionComposer.ComposeException) {
                // viewModelScope has no handler. Logging leaves the job
                // failed-closed: _validSpend is already false.
                Timber.e(ex, "unable to compose")
                // #669: no verdict lands from a dead job - close the
                // window so the note cannot hang.
                _composing.postValue(false)
            }
        }
        job?.invokeOnCompletion {
            if (it != null) {
                Timber.e("send-job %s", it.javaClass.simpleName)
                viewModelScope.launch(Dispatchers.Main) {
//                    Toast.makeText(requireContext(), it.message, Toast.LENGTH_SHORT).show()
                }
            }
        }

        return true
    }

    /**
     * #294: a bech32 address for the other network.
     *
     * isValidBitcoinAddress() decodes bech32 without comparing the human
     * readable part to the active network, so a mainnet bc1 address passes it
     * on testnet and then fails inside compose() with no explanation. Base58
     * addresses are already rejected by that function, since it builds an
     * Address against the active NetworkParameters.
     */
    internal fun isWrongNetworkAddress(address: String): Boolean {
        val hrp = address.lowercase().take(2)
        if (hrp != "bc" && hrp != "tb") return false
        return if (SentinelState.isTestNet()) hrp == "bc" else hrp == "tb"
    }

    /**
     * #612: the amount in whole sats. The screen parses the BTC text
     * with [SatsAmount.parseBtc]; nothing here goes through a Double.
     */
    fun setAmountSats(sats: Long) {
        invalidateReviewedSnapshot()
        enteredAmountSats = sats
        spendAll = false
        _spendAllSentSats.value = null
        prepareSpend()
    }

    /**
     * #612: Retry on a Dojo or prev-tx failure. Composes the same inputs
     * again; prev txs that already verified are not fetched again.
     */
    fun retryCompose() {
        prepareSpend()
    }

    /**
     * #612: the available total was tapped. Compose spends every spendable
     * coin (do-not-spend excluded, the pinned set while coins are pinned)
     * to one output, whatever [displayedSats] says. [displayedSats], then
     * the net amount once a compose succeeds, is the typed amount if
     * spend-all is later dropped by an account change.
     */
    fun setSpendAll(displayedSats: Long) {
        invalidateReviewedSnapshot()
        enteredAmountSats = displayedSats
        spendAll = true
        _spendAllSentSats.value = null
        prepareSpend()
    }

    internal fun isSpendAll(): Boolean = spendAll

    /**
     * #612: the account changed under a spend-all. What the field shows
     * (the last spend-all's net amount, or the tapped figure if none
     * composed) becomes a typed amount.
     */
    @VisibleForTesting
    internal fun dropSpendAll() {
        spendAll = false
        _spendAllSentSats.value = null
    }

    private val utxoObserver: Observer<List<Utxo>> = Observer { raw ->
        applySelectableUtxos(raw)
    }

    /** Re-apply the hide after a sync that did not rewrite the UTXO rows. */
    fun refreshUnsyncedPubs() {
        if (lastRawUtxos.isEmpty()) return
        applySelectableUtxos(lastRawUtxos)
    }

    /**
     * #612: the collection was updated (a sync pushes it once per key).
     * The coins themselves arrive through the UTXO table observer; what
     * can change here without a row write is which XPUBs are hidden for a
     * failed sync. Re-apply only then, so a sync does not recompose once
     * per key for nothing.
     */
    fun onCollectionUpdated() {
        if (lastRawUtxos.isEmpty()) return
        if (hiddenPubs(lastRawUtxos) != lastHiddenPubs) {
            applySelectableUtxos(lastRawUtxos)
        }
    }

    /**
     * #612: a do-not-spend mark changed. Marks do not rewrite the UTXO
     * rows, so the figure and the pool are re-derived from the last rows,
     * and a reviewed input that is now frozen still closes the review.
     */
    fun onDoNotSpendChanged() {
        if (lastRawUtxos.isEmpty()) {
            recheckReviewedInputs()
            return
        }
        applySelectableUtxos(lastRawUtxos)
    }

    private fun hiddenPubs(raw: List<Utxo>): Set<String> =
        raw.map { it.pubKey }.filter { PubSyncHealth.isHidden(it) }.toSet()

    @VisibleForTesting
    internal fun applySelectableUtxos(raw: List<Utxo>) {
        lastRawUtxos = raw
        lastHiddenPubs = hiddenPubs(raw)
        val hidden = hiddenXpubCount(raw)
        _unsyncedXpubNote.value = unsyncedXpubNote(hidden)
        val visible = utxosSelectableForSend(raw)
        _selectableSpendable.value = spendableTotal(visible) { UtxoMetaUtil.has(it) }
        utxos.clear()
        utxos.addAll(visible)
        _utxoPool.value = visible
        // #566: resume and every coin-set write come through here.
        // Close the review only when a reviewed input itself is gone
        // or frozen. A rebuild of the composer is not that.
        noteReviewedInputs(raw) { UtxoMetaUtil.has(it) }
        if (utxos.isEmpty()) {
            block(SpendBlocker.NO_FUNDS)
        } else {
            prepareSpend()
        }
    }

    fun setDestinationAddress(enteredAddress: String) {
        invalidateReviewedSnapshot()
        this.address = enteredAddress
        // #635: a typed or pasted address is an external destination -
        // any pending own-collection walk is superseded.
        ownDestinationJob?.cancel()
        destinationGeneration++
        destination = Destination.External(enteredAddress)
        prepareSpend()
    }

    /**
     * #644: the label typed beside To, written at the Compose tap.
     * External typed destinations only - a fresh own-collection
     * walk address must stay unmarked, so it still counts as unused
     * when handed out later. A blank label writes nothing: a
     * compose is never a delete.
     */
    fun setDestinationLabel(label: String) {
        val external = (destination as? Destination.External)?.address ?: ""
        if (label.isBlank() || external.isBlank()) return
        labelWriteJob = viewModelScope.launch {
            labelRepository.setAddrLabel(external, label.trim())
        }
    }

    fun setFee(fee: Float) {
        Timber.i("setFee: $fee")
        val decFormat = NumberFormat.getInstance(Locale.US)
        decFormat.maximumFractionDigits = 3
        decFormat.minimumFractionDigits = 0
        var customValue = 0.0
        customValue = try {
            fee.toDouble()
        } catch (e: java.lang.Exception) {
            return
        }
        val suggestedFee = SuggestedFee()
        suggestedFee.isStressed = false
        suggestedFee.isOK = true
        suggestedFee.defaultPerKB = BigInteger.valueOf((customValue).toLong())
        FeeUtil.getInstance().suggestedFee = suggestedFee
        selectedFee = fee.toLong()
        feeInvalid = false
        invalidateReviewedSnapshot()
        prepareSpend()
    }

    /**
     * #77: the custom fee field holds no usable rate; block composing until
     * [setFee] is called with one.
     */
    fun setFeeInvalid() {
        if (feeInvalid) return
        invalidateReviewedSnapshot()
        feeInvalid = true
        prepareSpend()
    }

    /**
     * #685: open the Compose-tap window - the pair above the button
     * stays up from the tap through makeTx, the diagram build, and
     * the QR frames, so a many-input compose reads as work in
     * progress, not a hung button. Main thread, like every door
     * that flips [_composing]: setValue, not postValue.
     */
    fun beginComposeTap() {
        _composing.value = true
    }

    /** #685/#706: the review opens, or the tap refused or was cancelled - window closed. */
    fun endComposeTap() {
        _composing.value = false
    }

    /**
     * #566: take the snapshot the review screen will show and export.
     *
     * Called from the Compose tap, on the main thread, so [_psbt] is
     * published with [MutableLiveData.setValue] before the screen
     * opens. Refuses while a compose is still running and when the
     * bytes are missing or do not parse: [PSBT.toBytes] swallows a
     * serialization failure and returns null, and [PSBT.toString]
     * would then crash. Nothing is published in that case.
     */
    fun makeTx(): Boolean {
        snapshotError = null
        if (job?.isActive == true || _validSpend.value != true) {
            snapshotError = PsbtSnapshotError.REBUILD_IN_FLIGHT
            return false
        }
        val params = SentinelState.getNetworkParam()
        val live = transactionComposer.getPSBT()
        val raw = try {
            live?.toBytes()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Exception) {
            Timber.e(t, "PSBT bytes were not usable")
            null
        }
        if (params == null || PsbtFileExport.refusal(raw, params) != null || raw == null) {
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        val parsed = try {
            PSBT.fromBytes(raw, params)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Exception) {
            Timber.e(t, "PSBT bytes did not parse")
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        val inputs = parsed.transaction?.inputs.orEmpty()
        if (!parsed.isParseOK || inputs.isEmpty()) {
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        // Same "txid:vout" key the coin picker stores, taken from the
        // parsed bytes so a later edit of the live PSBT cannot move them.
        val outpoints = try {
            inputs.map { input ->
                val outpoint = input.outpoint ?: return@map null
                "${outpoint.hash}:${outpoint.index}"
            }.filterNotNull().toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Exception) {
            Timber.e(t, "PSBT inputs were not usable")
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        if (outpoints.size != inputs.size) {
            snapshotError = PsbtSnapshotError.UNUSABLE
            return false
        }
        reviewedPsbt = ReviewedPsbt(raw.copyOf(), outpoints, address)
        _psbt.value = Hex.toHexString(raw)
        return true
    }

    /**
     * #635: build the pre-QR diagram for the reviewed snapshot.
     *
     * The snapshot is walked here - inputs and outputs as plain data -
     * and the pure builder in TxDiagram.kt classifies it. Input values
     * come from the pool the snapshot was composed from, captured on
     * the main thread next to the makeTx that verified it; a reviewed
     * input missing from the pool closes the review (#566) before this
     * runs. A snapshot that no longer parses, or a wallet with no
     * network parameters, clears the diagram and says so in the log -
     * never a partial one.
     */
    fun buildTxDiagram() {
        val snapshot = reviewedPsbt
        if (snapshot == null) {
            _txDiagram.value = null
            return
        }
        val params = SentinelState.getNetworkParam()
        if (params == null) {
            Timber.e("tx diagram: no network parameters")
            diagramGeneration++
            _txDiagram.value = null
            return
        }
        val generation = ++diagramGeneration
        // L3: the destination the snapshot was composed for, not the
        // field's current text.
        val destination = snapshot.destination
        val pool = lastRawUtxos.associate {
            "${it.txHash}:${it.txOutputN}" to (it.value ?: 0L)
        }
        viewModelScope.launch(Dispatchers.Default) {
            // #644: the label write fired at this compose tap joins
            // here, so the label read in diagramFor never races it.
            labelWriteJob?.join()
            val diagram = try {
                val parsed = PSBT.fromBytes(snapshot.bytes.copyOf(), params)
                val tx = parsed.transaction
                    ?: throw IllegalStateException("snapshot held no unsigned tx")
                val inputs = tx.inputs.map { input ->
                    val key = "${input.outpoint.hash}:${input.outpoint.index}"
                    TxDiagramInput(outpoint = key, sats = pool[key] ?: 0L)
                }
                val outputs = tx.outputs.map { output ->
                    TxDiagramOutput(script = output.scriptBytes, sats = output.value.value)
                }
                val (coinLabels, addressLabels) = diagramLabels()
                diagramFor(
                    inputs = inputs,
                    outputs = outputs,
                    destinationAddress = destination,
                    params = params,
                    coinLabels = coinLabels,
                    addressLabels = addressLabels,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Exception) {
                Timber.e(t, "tx diagram build failed")
                null
            }
            withContext(Dispatchers.Main) {
                if (generation != diagramGeneration) return@withContext
                _txDiagram.value = diagram
            }
        }
    }

    /** Coin and address labels the diagram reads. A seam so a test needs no label store. */
    @VisibleForTesting
    internal var diagramLabels: suspend () -> Pair<Map<String, String>, Map<String, String>> = {
        labelRepository.getAll().associate { "${it.txid}:${it.vout}" to it.label } to
            labelRepository.addrLabels()
    }

    /** #566: the bytes [makeTx] captured. Null when there is no review. */
    fun getPsbtBytes(): ByteArray? = reviewedPsbt?.bytes?.copyOf()

    /** #566: why the last [makeTx] returned false. Null after it is read. */
    fun takeSnapshotError(): PsbtSnapshotError? =
        snapshotError.also { snapshotError = null }

    /**
     * #566: directory that holds the per-share cache files. Set by the
     * screen. [clearReviewedPsbt] deletes them.
     */
    private var shareCacheDir: File? = null

    fun bindShareCache(dir: File) {
        shareCacheDir = dir
    }

    /**
     * #566: drop the reviewed PSBT. The screen calls this when the
     * review closes; [setPublicKey] calls it when the account changes.
     * Each share file in [shareCacheDir] is deleted with it.
     */
    fun clearReviewedPsbt() {
        reviewedPsbt = null
        snapshotError = null
        _psbt.value = ""
        diagramGeneration++
        _txDiagram.value = null
        shareCacheDir?.let { PsbtShareFiles.deleteAll(it) }
    }

    /**
     * An edit to the amount, the fee or the destination while a
     * reviewed snapshot is held: the snapshot no longer describes what
     * the form says. Drop it and close the review with a say-so, so
     * nothing reviewed can be exported after the form moved.
     */
    private fun invalidateReviewedSnapshot() {
        if (reviewedPsbt == null) return
        clearReviewedPsbt()
        _freshReview.value = R.string.send_review_edited
    }

    fun consumeFreshReview() {
        _freshReview.value = null
    }

    /** The outpoints [makeTx] froze into the snapshot. Empty when there is no review. */
    internal fun reviewedOutpoints(): Set<String> = reviewedPsbt?.outpoints ?: emptySet()

    /**
     * #566: a reviewed input spent elsewhere is absent from [raw]; a
     * reviewed input frozen since the review is [isBlocked]. Either
     * one closes the review. Any other coin arriving, leaving, or
     * being frozen does not.
     *
     * @return the fresh-review string, or null when the review still holds.
     */
    internal fun noteReviewedInputs(
        raw: List<Utxo>,
        isBlocked: (Utxo) -> Boolean,
    ): Int? {
        val reviewed = reviewedPsbt ?: return null
        val resolution = CoinSelection.resolve(reviewed.outpoints, raw, isBlocked)
        if (resolution is CoinSelection.Resolution.Missing) {
            // #679: mid-round the pool is half-written - the reviewed coin
            // may only be un-refetched. The review holds, silently; the
            // next committed read re-renders the honest verdict.
            if (isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)) {
                return null
            }
        }
        if (resolution is CoinSelection.Resolution.Missing ||
            resolution is CoinSelection.Resolution.Blocked
        ) {
            clearReviewedPsbt()
            _freshReview.value = R.string.send_review_inputs_changed
            return R.string.send_review_inputs_changed
        }
        return null
    }

    /**
     * #566: a do-not-spend mark does not rewrite the UTXO rows, so the
     * table observer never runs. The screen calls this when the marks
     * change. No reviewed snapshot, or no coin set yet, is a no-op:
     * an empty pool must not look like every input was spent.
     */
    fun recheckReviewedInputs(): Boolean {
        val raw = lastRawUtxos
        if (raw.isEmpty() || reviewedPsbt == null) return true
        // #679: mid-round the pool cannot judge a reviewed input - the
        // Broadcast door aborts silently and the review holds until the
        // round ends. A genuinely missing input closes on the next
        // committed read.
        if (isSyncInFlight(SyncStateBus.syncState.value ?: SyncState.Idle)) {
            return false
        }
        // #635: null back means the review still holds. False means
        // noteReviewedInputs closed the review and posted its toast
        // (#566) - the Broadcast door aborts on it.
        return noteReviewedInputs(raw) { UtxoMetaUtil.has(it) } == null
    }

    /**
     * #635: destination becomes one of our own collections. Walks that
     * pub's receive chain to the first unused address - unused meaning
     * no output in the synced history pays it and no addr label marks
     * it as handed out - then re-derives the same index from the
     * wallet's own keys and requires a byte-for-byte match before the
     * destination is verified. A walk that exhausts, a derivation that
     * comes back null, or a mismatch all refuse the destination
     * loudly; none of them ever fall back to a raw string.
     *
     * Generation-guarded like prepareSpend: a walk for a superseded
     * selection (account switch, or a typed address arriving) never
     * publishes.
     */
    fun setOwnDestination(collectionId: String, pub: PubKeyModel) {
        invalidateReviewedSnapshot()
        ownDestinationJob?.cancel()
        val generation = ++destinationGeneration
        // #654: classify the pub by its OWN xpub serialization before
        // anything walks - the walk (firstFresh/derivedReceiveAddress)
        // derives on the ACTIVE network parameters, so a cross-network
        // key derives an address that is valid on the wrong network
        // and belongs to no wallet the recipient tracks
        // (DestinationNetworkGuard.kt). The WRONG_NETWORK blocker cannot
        // catch this class: it compares the DERIVED address's hrp
        // against the active network, which the derivation already
        // used, so the derived address always looks right. Refused
        // here the walk never launches, so no index is consumed
        // (#646 leg 4) - and any future caller of this door inherits
        // the refusal.
        val activeIsTestnet = SentinelState.isTestNet()
        if (pubIsCrossNetwork(pub, activeIsTestnet)) {
            destination = Destination.External("")
            address = ""
            destinationWalkedIndex = null
            // #654 QA: the refusal names both networks - the single
            // generic sentence ran past the system toast's width and
            // was cut on device.
            _destinationNotice.value =
                if (activeIsTestnet) R.string.send_destination_cross_network_testnet
                else R.string.send_destination_cross_network_mainnet
            prepareSpend()
            return
        }
        ownDestinationJob = viewModelScope.launch(Dispatchers.Default) {
            val historyAddresses = txDao.getAllForPub(collectionId, pub.pubKey)
                .flatMap { tx -> tx.out }
                .mapNotNull { it.addr }
                .toSet()
            val labelled = labelRepository.labelledAddrRefs()
            val walk = firstFresh(
                start = pub.account_index,
                ceiling = RECEIVE_WALK_CEILING,
                usedAddresses = historyAddresses,
                isLabelled = { it in labelled },
                derive = { index -> derivedReceiveAddress(pub.pubKey, pub.type, index) },
            )
            // L5: the walk's address must pay the script an independent
            // derivation puts at the same index - bytes, not strings.
            val verified = walk is FreshWalk.Found &&
                walkAddressMatches(walk.address, pub.pubKey, pub.type, walk.index)
            withContext(Dispatchers.Main) {
                if (generation != destinationGeneration) return@withContext
                when {
                    verified -> {
                        val found = walk as FreshWalk.Found
                        destination = Destination.Own(collectionId, pub.pubKey, found.address, true)
                        address = found.address
                        destinationWalkedIndex = found.index
                        _destinationNotice.value = R.string.send_destination_fresh_confirmed
                    }
                    walk is FreshWalk.Found -> {
                        destinationWalkedIndex = null
                        // The walk found an address the re-derivation does
                        // not reproduce. Refuse - never hand out an
                        // unmatched pair.
                        destination = Destination.Own(collectionId, pub.pubKey, walk.address, false)
                        _destinationNotice.value = R.string.send_destination_unverified
                    }
                    else -> {
                        destinationWalkedIndex = null
                        destination = Destination.External("")
                        // #635: the walk refused - the stale typed address must not
                        // survive as the compose destination behind a cleared field.
                        address = ""
                        _destinationNotice.value = R.string.send_destination_none_fresh
                    }
                }
                prepareSpend()
            }
        }
    }

    /** #635: the notice is shown once; consuming clears it. */
    fun consumeDestinationNotice() {
        _destinationNotice.value = null
    }

    /**
     * #635: the address the destination resolves to right now - the
     * fresh receive address for an own destination, the typed string
     * for an external one, null when the field should stay clear. The
     * screen's To field reads it when the verdict notice lands.
     */
    fun destinationAddress(): String? = when (val d = destination) {
        is Destination.Own -> d.freshAddress
        is Destination.External -> d.address.ifBlank { null }
    }

    override fun onCleared() {
        // #679: the bus observer is process-lived, this ViewModel is not.
        SyncStateBus.syncState.removeObserver(syncStateObserver)
        super.onCleared()
    }

    private class ReviewedPsbt(
        val bytes: ByteArray,
        val outpoints: Set<String>,
        val destination: String,
    )
}

/**
 * #702/#704: true when [reason] must stay silent because a sync round
 * is still in flight and its table writes will re-land the verdict.
 * The pool-derived verdicts are held - the compose refusal and the
 * no-funds and insufficient-funds reads of the pool it is rewriting.
 * Every form error and every honest refusal, NO_DOJO included, speaks.
 */
internal fun shouldBeQuiet(reason: SendViewModel.SpendBlocker, roundInFlight: Boolean): Boolean {
    if (!roundInFlight) return false
    return reason == SendViewModel.SpendBlocker.CANNOT_COMPOSE ||
        reason == SendViewModel.SpendBlocker.NO_FUNDS ||
        reason == SendViewModel.SpendBlocker.INSUFFICIENT_FUNDS
}

/**
 * #612: the spendable total of [pool], the coins compose would be given.
 * A do-not-spend mark only removes a coin that is in [pool], so a mark on
 * a coin that has since been spent no longer lowers the figure.
 */
internal fun spendableTotal(pool: List<Utxo>, isBlocked: (Utxo) -> Boolean): Long =
    pool.filter { !isBlocked(it) }.sumOf { it.value ?: 0L }
