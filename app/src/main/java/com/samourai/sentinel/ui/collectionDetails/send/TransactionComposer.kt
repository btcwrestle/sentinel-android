package com.samourai.sentinel.ui.collectionDetails.send

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.samourai.sentinel.R
import com.samourai.sentinel.api.ApiService
import com.samourai.sentinel.core.SentinelState
import com.samourai.sentinel.core.SentinelState.Companion.bDust
import com.samourai.sentinel.core.hd.HD_Account
import com.samourai.sentinel.core.segwit.P2SH_P2WPKH
import com.samourai.sentinel.data.AddressTypes
import com.samourai.sentinel.data.PubKeyModel
import com.samourai.sentinel.data.Utxo
import com.samourai.sentinel.send.FeeUtil
import com.samourai.sentinel.send.SendFactory
import com.samourai.sentinel.util.FormatsUtil
import com.samourai.wallet.psbt.PSBT
import com.samourai.wallet.segwit.SegwitAddress
import com.samourai.wallet.segwit.bech32.Bech32UtilGeneric
import com.samourai.wallet.send.MyTransactionOutPoint
import com.samourai.wallet.send.UTXO
import com.samourai.wallet.util.FormatsUtilGeneric
import com.samourai.wallet.util.XPUB
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.apache.commons.codec.binary.Hex
import org.apache.commons.lang3.tuple.Triple
import org.bitcoinj.core.Address
import org.bitcoinj.core.ECKey
import org.bitcoinj.core.NetworkParameters
import org.bitcoinj.core.Transaction
import org.bitcoinj.params.MainNetParams
import org.bitcoinj.script.ScriptBuilder
import com.samourai.sentinel.helpers.SafeJson
import org.koin.java.KoinJavaComponent
import timber.log.Timber
import java.math.BigInteger
import java.util.Collections
import java.util.Vector


/**
 * sentinel-android
 */
class TransactionComposer {

    open class ComposeException(displayMessage: String) : Exception(displayMessage)

    /**
     * The destination pays this wallet's next change script, so the
     * payment amount would be overwritten in the receivers map. The
     * send screen names this instead of the generic compose refusal.
     */
    class ChangeIsDestinationException :
        ComposeException("Change address is the destination")

    /**
     * #612: the previous transaction of an input could not be checked.
     * [dojoUnreachable] is true when the Dojo did not answer usefully (a
     * transport failure, an expired login the refresh could not renew, or
     * a server error), so trying again can work. False when the Dojo
     * answered and the answer did not verify. The message is the same
     * generic sentence either way and names no input.
     */
    class PrevTxException(val dojoUnreachable: Boolean, displayMessage: String) :
        ComposeException(displayMessage)

    /**
     * #190: a pinned (explicit) input set that cannot cover the amount plus
     * the fee at the selected rate. Separate from [ComposeException] so the
     * send screen can say "your selected coins are not enough" instead of
     * the undifferentiated cannot-compose message.
     */
    class InsufficientSelectionException(val selectedSats: Long, val requiredSats: Long) :
        Exception("Selected coins ($selectedSats sats) do not cover amount + fee ($requiredSats sats)")

    private var changeECKey: ECKey? = null
    private var changeIndex: Int? = null
    private var psbt: PSBT? = null
    private var balance: Long = 0L
    private var selectedUtxos: ArrayList<UTXO> = arrayListOf()
    private var selectPubKeyModel: List<PubKeyModel?> = listOf();
    private var address: String = ""
    private var amount: Long = 0L
    private var selectedFee = 0L;
    private var receivers: HashMap<String, BigInteger> = hashMapOf()
    private var feeCallBack: ((Long, minerFee: Long) -> Unit)? = null;
    private val minerFeeChannel = Channel<Long>()
    private val apiService: ApiService by KoinJavaComponent.inject(ApiService::class.java)
    private val HARDENED = 2147483648
    private val composeMutex = Mutex()

    /**
     * #612: prev-tx hex by txid, kept for the life of this composer (one
     * Send screen) once it has hashed to its txid. A prev tx never changes,
     * so a recompose (fee slider, a new coin, Retry) does not fetch every
     * input over Tor again. The output index, value and script are still
     * checked against it on every compose. Only touched under [composeMutex].
     */
    private val verifiedPrevTxHex = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > PREV_TX_CACHE_MAX
    }

    fun setBalance(value: Long) {
        this.balance = value;
    }

    fun getMinerFee(): Channel<Long> {
        return minerFeeChannel
    }

    /**
     * #612: the payment output of the last compose that succeeded, in
     * sats. For a spend-all this is the coins' total minus the fee. Null
     * until a compose succeeds, and from the start of each compose.
     */
    @Volatile
    private var composedAmountSats: Long? = null

    fun getComposedAmountSats(): Long? = composedAmountSats

    /** #612: the miner fee of the last compose that succeeded, in sats. */
    @Volatile
    private var composedFeeSats: Long? = null

    fun getComposedFeeSats(): Long? = composedFeeSats

    fun setPubKey(selectPubKeyModel: List<PubKeyModel>) {
        this.selectPubKeyModel = selectPubKeyModel
    }

    /**
     * Builds the PSBT.
     *
     * #190: with [explicitSelection] false (the default) [inputUtxos] is a
     * candidate pool and the automatic selection below picks from it. With
     * [explicitSelection] true the caller has pinned the input set: every
     * coin in [inputUtxos] is spent and nothing else is, so the automatic
     * passes are skipped. Fee, change and dust are computed the same way
     * against whichever set was selected, and the PSBT is assembled by the
     * same SendFactory.makeTransaction call either way.
     *
     * #612: [inputAmountSats] is whole sats. It used to be a Double that
     * the screen had divided by 1e8 and multiplied back, which could land
     * one sat low and then miss the spend-all branch below.
     *
     * #612: [spendAll] is the user tapping the available total. Every coin
     * in [inputUtxos] is spent to one output of their sum minus the
     * one-output fee, with no change. [inputAmountSats] is ignored then,
     * so a figure that lags the coins cannot turn a max send into a dust
     * failure or a send that quietly leaves change. Read the amount that
     * was actually sent from [getComposedAmountSats].
     */
    suspend fun compose(
        inputUtxos: ArrayList<Utxo>,
        inputAddress: String,
        inputFee: Long,
        inputAmountSats: Long,
        explicitSelection: Boolean = false,
        spendAll: Boolean = false
    ): Boolean {
        composeMutex.withLock {
            // #635: the null check was dead - the field is declared
            // non-null, so a compose before any setPubKey crashed later
            // at selectPubKeyModel[0]. An empty list is the real "no
            // account" state; refuse it here - the send screen already
            // turns a false return into its cannot-compose message.
            if (selectPubKeyModel.isEmpty()) {
                return false;
            }
            receivers = hashMapOf()
            selectedUtxos = arrayListOf()
            balance = 0L
            composedAmountSats = null
            composedFeeSats = null
            amount = inputAmountSats
            address = inputAddress
            selectedFee = inputFee
            var totalValueSelected = 0L
            var change: Long
            var fee: BigInteger? = BigInteger.ZERO

            val xpub = XPUB(this.selectPubKeyModel[0]!!.pubKey)
            xpub.decode()
            val accountIdx1 = (xpub.child + HARDENED)

            val utxos: ArrayList<UTXO> = arrayListOf();
            for (utxoCoin in inputUtxos) {
                if (!selectPubKeyModel.any{it!!.pubKey == utxoCoin.pubKey}) {
                    // #190: a pinned coin outside the account being spent
                    // from must not be dropped quietly - the PSBT would then
                    // spend a different set than the one the user chose.
                    if (explicitSelection) {
                        throw ComposeException("Pinned coin is not in the selected account")
                    }
                    continue
                } else {
                    val u = UTXO()
                    val outs: MutableList<MyTransactionOutPoint> = ArrayList()
                    outs.add(utxoCoin.getOutPoints())
                    u.outpoints = outs
                    utxos.add(u)
                }
            }
            // sort in ascending order by value
            Collections.sort(utxos, UTXO.UTXOComparator())
            utxos.reverse()
            if (spendAll) {
                // #612: the amount is whatever these coins hold. The
                // max-send branch below then takes the one-output fee off it.
                if (utxos.isEmpty()) {
                    throw ComposeException("No coins to spend")
                }
                amount = utxos.sumOf { it.value }
                if (!explicitSelection) {
                    for (u in utxos) {
                        selectedUtxos.add(u)
                        totalValueSelected += u.value
                    }
                }
            }
            receivers[address] = BigInteger.valueOf(amount)
            if (explicitSelection) {
                // #190: the pinned set is the selection. No threshold loops.
                if (utxos.isEmpty()) {
                    throw ComposeException("No coins selected")
                }
                for (u in utxos) {
                    selectedUtxos.add(u)
                    totalValueSelected += u.value
                }
                if (totalValueSelected < amount) {
                    throw InsufficientSelectionException(totalValueSelected, amount)
                }
            }
            // get smallest 1 UTXO > than spend + fee + dust
            for (u in utxos) {
                if (explicitSelection || spendAll) break
                val outpointTypes: Triple<Int, Int, Int> =
                    FeeUtil.getInstance().getOutpointCount(Vector(u.outpoints))
                if (u.value >= amount + bDust.toLong() + FeeUtil.getInstance().estimatedFeeSegwit(
                        outpointTypes.left,
                        outpointTypes.middle,
                        outpointTypes.right,
                        2
                    ).toLong()
                ) {
                    selectedUtxos.add(u)
                    totalValueSelected += u.value
                    Timber.i("single output")
                    Timber.i("amount:$amount")
                    Timber.i("value selected:" + u.value)
                    Timber.i("total value selected:$totalValueSelected")
                    Timber.i("nb inputs:" + u.outpoints.size)
                    break
                }
            }

            if (selectedUtxos.size == 0 && !explicitSelection && !spendAll) {
                // sort in descending order by value
                Collections.sort(utxos, UTXO.UTXOComparator())
                var selected = 0
                var p2pkh = 0
                var p2sh_p2wpkh = 0
                var p2wpkh = 0

                // get largest UTXOs > than spend + fee + dust
                for (u in utxos) {
                    selectedUtxos.add(u)
                    totalValueSelected += u.value
                    selected += u.outpoints.size

//                            Log.d("SendActivity", "value selected:" + u.getValue());
//                            Log.d("SendActivity", "total value selected/threshold:" + totalValueSelected + "/" + (amount + SamouraiWallet.bDust.longValue() + FeeUtil.getInstance().estimatedFee(selected, 2).longValue()));
                    val outpointTypes: Triple<Int, Int, Int> =
                        FeeUtil.getInstance().getOutpointCount(Vector(u.outpoints))
                    p2pkh += outpointTypes.left
                    p2sh_p2wpkh += outpointTypes.middle
                    p2wpkh += outpointTypes.right
                    if (totalValueSelected >= amount + bDust.toLong() + FeeUtil.getInstance()
                            .estimatedFeeSegwit(p2pkh, p2sh_p2wpkh, p2wpkh, 2).toLong()
                    ) {

                        break
                    }
                }
            }

            change = totalValueSelected - (amount + fee!!.toLong())

            // #190: this pre-fee check is skipped for a pinned set - a set
            // that covers the amount but not the fee would read as "dust"
            // here. The post-fee checks below cover both outcomes.
            if (!explicitSelection && !spendAll && change > 0L && change < bDust.toLong()) {
                throw ComposeException("Change is dust 1")
            }

            val outpoints: MutableList<MyTransactionOutPoint?> = ArrayList()

            for (utxo in selectedUtxos) {
                balance += utxo.value
            }
//            List<UTXO> utxos = preselectedUTXOs;
            // sort in descending order by value
            for (utxo in selectedUtxos) {
                outpoints.addAll(utxo.outpoints)
            }
            val outpointTypes = FeeUtil.getInstance().getOutpointCount(Vector(outpoints))
            fee = FeeUtil.getInstance().estimatedFeeSegwit(
                outpointTypes.left,
                outpointTypes.middle,
                outpointTypes.right,
                2
            )
            if (spendAll || amount == balance) {
                fee = FeeUtil.getInstance().estimatedFeeSegwit(
                    outpointTypes.left,
                    outpointTypes.middle,
                    outpointTypes.right,
                    1
                )
                amount -= fee.toLong()
                if (amount < bDust.toLong()) {
                    throw ComposeException("Amount after fee is dust")
                }
                receivers.clear()
                receivers[address] = BigInteger.valueOf(amount)

                // #635: spend-all exact-zero invariant. This branch fires
                // when the pre-fee amount equalled the selected balance,
                // so selected - amount - fee must be exactly zero here.
                // Any drift - a rounding change, a fee edit - would
                // otherwise surface as dust or a stray change output in a
                // PSBT whose numbers no longer match what was reviewed.
                val spendAllRemainder =
                    totalValueSelected - (amount.toLong() + fee.toLong()) +
                        remainderDriftForTest
                if (spendAllRemainder != 0L) {
                    throw ComposeException(
                        "Spend-all remainder is not zero ($spendAllRemainder)"
                    )
                }

            }

            change = totalValueSelected - (amount + fee.toLong())
            if (explicitSelection && change < 0L) {
                // #190: the auto passes can always reach for another coin;
                // a pinned set cannot. Say so rather than reporting dust.
                throw InsufficientSelectionException(
                    totalValueSelected,
                    amount + fee.toLong()
                )
            }
            //
            //                    Log.d("SendActivity", "change:" + change);

            if (change < bDust.toLong() && change != 0L) { // allow change to be 0 to make full UTXO spends.
                throw ComposeException("Change is dust 2")
            }
            var changeType = "P2PKH"
            if (FormatsUtilGeneric.getInstance().isValidBech32(address))
                changeType = "P2WPKH"
            else if (Address.fromBase58(SentinelState.getNetworkParam(), address).isP2SHAddress)
                changeType = "P2SH"

            val changeAddress = getNextChangeAddress(accountIdx1, changeType)
                ?: throw ComposeException("Change address is invalid");

            // #635: receivers is keyed by address, so a change address
            // equal to the destination would overwrite the payment amount
            // with the change value on the next line. Refused always -
            // including a spend-all whose zero-value entry would be
            // stripped a few lines down - so the rule never depends on
            // downstream cleanup staying correct.
            if (sameOutputScript(changeAddress, address)) {
                throw ChangeIsDestinationException()
            }
            receivers[changeAddress] = BigInteger.valueOf(change)


            val outPoints: ArrayList<MyTransactionOutPoint> = ArrayList()


            for (u in selectedUtxos) {
                outPoints.addAll(u.outpoints)
            }

            val iterator = receivers.iterator()
            while (iterator.hasNext()) {
                val receiver = iterator.next()
                if (receiver.value.toLong() == 0L) {
                    iterator.remove()
                }
            }

            val transaction = try {
                SendFactory.getInstance()
                    .makeTransaction(accountIdx1.toInt(), outPoints, receivers)
            } catch (e: CancellationException) {
                // A cancelled compose is not an "Unable to create tx".
                throw e
            } catch (e: Exception) {
                throw ComposeException("Unable to create tx").apply { initCause(e) }
            }

            psbt = PSBT(transaction)

            val networkParameters = SentinelState.getNetworkParam();
            val type = if (networkParameters is MainNetParams) 0 else 1

            val purpose1 = selectPubKeyModel[0]?.getPurpose();
            val data =
                if (selectPubKeyModel[0]?.fingerPrint != null) selectPubKeyModel[0]?.fingerPrint?.toCharArray() else "00000000".toCharArray()

            /*
        psbt!!.addOutput(
            networkParameters,
            Hex.decodeHex(data),
            changeECKey,
            purpose!!,
            type,
            getAccount()!!.id,
            1,
            changeIndex!!
        )

         */

            //external receiving address output
            /*
        psbt!!.addOutput(
            PSBT.PSBT_OUT_BIP32_DERIVATION,
            //org.bouncycastle.util.encoders.Hex.decode("028aeea96b86f67d91af6f3bee75abbd5e85976a4fe489b0d1c4851f744b58e2b5"),
            changeECKey!!.getPubKey(),
            PSBT.writeBIP32Derivation(Hex.decodeHex(data), purpose!!, type, getAccount()!!.id, 0, changeIndex!!)
        )

         */

            // #668: outputs are shuffled at compose, so the change output is
            // not a fixed index. A signer that trusts PSBT_OUT_BIP32_DERIVATION
            // will display that output as change, so the derivation belongs
            // only on the output whose script is the wallet change path.
            // Spend-all / sweep drops the zero-value change receiver and must
            // not label the payment as change. One map per real output.
            val purpose = purpose1!!
            val changeScript = if (change > 0L) scriptForAddress(changeAddress) else null
            for (out in transaction.outputs) {
                if (changeScript != null && out.scriptBytes.contentEquals(changeScript)) {
                    psbt!!.addOutput(
                        PSBT.PSBT_OUT_BIP32_DERIVATION,
                        changeECKey!!.getPubKey(),
                        PSBT.writeBIP32Derivation(
                            Hex.decodeHex(data),
                            purpose,
                            type,
                            getAccount()!!.id,
                            1,
                            changeIndex!!
                        )
                    )
                }
                psbt!!.addOutputSeparator()
            }

            /*
        psbt!!.addOutput(
            networkParameters,
            Hex.decodeHex(data),
            changeECKey,
            purpose,
            type,
            getAccount()!!.id,
            0,
            changeIndex!!
        )
         */

            psbt?.addGlobalUnsignedTx(String(Hex.encodeHex(transaction.bitcoinSerialize())));
            psbt?.addGlobalXpubRecord(
                PSBT.deserializeXPUB(getAccount()?.xpubstr()),
                Hex.decodeHex(data),
                purpose,
                type,
                getAccount()!!.id
            );
            psbt?.addGlobalSeparator();

            for (outPoint in outPoints) {
                for (input in inputUtxos) {
                    if (input.txHash == outPoint.hash.toString() && outPoint.txOutputN == input.txOutputN) {
                        val inputXpub = XPUB(input.pubKey)
                        inputXpub.decode()
                        val accountIdx = (inputXpub.child + HARDENED)
                        val purpose = selectPubKeyModel.filter { it?.pubKey.equals(input.pubKey) }[0]?.getPurpose()!!

                        val path: String = input.path;
                        val addressIndex: Int = path.split("/".toRegex()).toTypedArray()[2].toInt()
                        val chainIndex = path.split("/".toRegex()).toTypedArray()[1].toInt()
                        val derivedAddress = if (chainIndex == 1) {
                            getAccount(input.pubKey)?.change?.getAddressAt(addressIndex)
                        } else {
                            getAccount(input.pubKey)?.receive?.getAddressAt(addressIndex)
                        }
                        val eckeyInput = derivedAddress?.ecKey

                        val (prevTxHex, verifiedValue, prevScript) = verifyPrevTx(outPoint)
                        // #477: the prev tx must pay the script this wallet
                        // derives for the input's own path. Purpose comes
                        // from the wallet's own model, the key from the
                        // wallet's own derivation - never from the Dojo
                        // payload. A mismatch is a lying Dojo serving an
                        // input the wallet does not control: fail closed
                        // before any input map is built.
                        val derivedScript = derivedInputScript(
                            purpose,
                            derivedAddress?.addressString,
                            eckeyInput,
                            SentinelState.getNetworkParam()
                                ?: throw ComposeException("Network parameters unavailable")
                        ) ?: throw ComposeException(
                            "Cannot derive script for purpose $purpose (${input.txHash})"
                        )
                        if (!derivedScript.contentEquals(prevScript)) {
                            throw ComposeException(
                                "Prev tx script does not match derived address (${input.txHash})"
                            )
                        }
                        if (purpose == 84 && FormatsUtil.isValidBech32(input.addr!!)) {
                            psbt?.addInput(
                                networkParameters,
                                Hex.decodeHex(data),
                                eckeyInput,
                                verifiedValue,
                                purpose,
                                type,
                                accountIdx.toInt(),
                                chainIndex,
                                addressIndex,
                                prevTxHex,
                                input.txOutputN!!
                            )
                        } else if (purpose == 49 || Address.fromBase58(
                                SentinelState.getNetworkParam(),
                                input.addr!!
                            ).isP2SHAddress
                        ) {
                                psbt!!.addInputCompatibility(
                                    networkParameters,
                                    Hex.decodeHex(data),
                                    eckeyInput,
                                    verifiedValue,
                                    purpose,
                                    type,
                                    accountIdx.toInt(),
                                    chainIndex,
                                    addressIndex,
                                    prevTxHex,
                                    input.txOutputN!!
                                );
                        } else if (purpose == 44 || !FormatsUtil.isValidBech32(input.addr!!)) {

                            psbt?.addInputLegacy(
                                networkParameters,
                                Hex.decodeHex(data),
                                eckeyInput,
                                verifiedValue,
                                purpose,
                                type,
                                accountIdx.toInt(),
                                chainIndex,
                                addressIndex,
                                prevTxHex,
                                input.txOutputN!!
                            );
                        }
                        break
                    }
                }
            }

            if (psbt != null) {
                fee?.let {
                    Timber.i("compose: ${fee} ${feeCallBack.hashCode()}")
                }
            }

            composedAmountSats = amount
            composedFeeSats = fee.toLong()
            // #612: the fee is announced only once the PSBT exists. It used
            // to go out before the prev-tx fetches, so Total miner fee could
            // show next to a button that was still waiting on the Dojo, or
            // that the compose then failed.
            minerFeeChannel.send(fee.toLong())
            return true
        }
    }

    /**
     * #469: fetches the prev transaction for [outPoint] and checks it against
     * what Dojo reported, before any input map is built.
     *
     * A SegWit signature commits to PSBT_IN_WITNESS_UTXO and a legacy
     * signature commits to the whole prev tx, so a compromised Dojo could
     * otherwise have the wallet sign whatever amount it reported: the
     * native-SegWit branch (84) never fetched the prev tx at all, and the
     * other two fetched it but trusted it.
     *
     * Returns the prev-tx hex, the on-chain output value, and the output's
     * scriptPubKey; every branch consumes those. Fails closed with [ComposeException] on any fetch,
     * parse, hash, bounds or value problem - the send screen reports
     * cannot-compose instead of building a PSBT from unverified data.
     * The exception text is the generic [R.string.send_error_prev_tx_unverified]
     * sentence. It does not carry the input txid or the HTTP status, and
     * this path does not log them.
     *
     * #612: the hex is fetched once per Send screen; see [verifiedPrevTxHex].
     *
     * The hash check compares Transaction.getHash objects: getHash()
     * serializes with TransactionOptions.NONE (no witness bytes, no
     * marker/flag) before the double-SHA256, which is exactly the txid Dojo
     * quotes for both SegWit and legacy prev txs. Never hash
     * bitcoinSerialize() here - the public serializer includes witness
     * bytes and would not match a txid for a witnessed prev tx.
     */
    private suspend fun verifyPrevTx(outPoint: MyTransactionOutPoint): kotlin.Triple<String, Long, ByteArray> {
        val txid = outPoint.hash.toString()
        val cached = verifiedPrevTxHex[txid]
        val hex = cached ?: fetchPrevTxHex(txid)
        val prevTx = try {
            Transaction(SentinelState.getNetworkParam(), Hex.decodeHex(hex.toCharArray()))
        } catch (e: Exception) {
            throw unverifiedPrevTx(e)
        }
        if (prevTx.hash != outPoint.hash) {
            throw unverifiedPrevTx()
        }
        if (cached == null) {
            verifiedPrevTxHex[txid] = hex
        }
        val outputIndex = outPoint.txOutputN
        if (outputIndex < 0 || outputIndex >= prevTx.outputs.size) {
            throw unverifiedPrevTx()
        }
        val prevOutput = prevTx.getOutput(outputIndex.toLong())
        val verifiedValue = prevOutput.value.value
        if (verifiedValue != outPoint.value.value) {
            throw unverifiedPrevTx()
        }
        // #477: the output's scriptPubKey rides along so the compose loop
        // can hold it against the wallet's own derivation for the input's
        // path - a genuine prev tx with the right value still must pay a
        // script this wallet controls, or a lying Dojo can make the wallet
        // build inputs it does not own.
        return kotlin.Triple(hex, verifiedValue, prevOutput.scriptBytes)
    }

    /**
     * The prev-tx hex for [txid] from the Dojo. getTxHex refreshes an
     * expired login once and resends (the same retry Rescan Xpub uses), so
     * a 401 that reaches here is one the refresh could not fix.
     */
    private suspend fun fetchPrevTxHex(txid: String): String {
        // #503: same transport as the sweep prev-tx fetch. getTxHex caps
        // the body while the socket is read; a check of the string below
        // would already be holding the whole response.
        val response = try {
            apiService.getTxHex(txid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.samourai.sentinel.util.ImportTooLargeException) {
            // The Dojo answered, with more than a prev tx can be.
            throw unverifiedPrevTx(e)
        } catch (e: Exception) {
            throw unverifiedPrevTx(e, dojoUnreachable = true)
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw unverifiedPrevTx(dojoUnreachable = isDojoUnavailableStatus(code))
        }
        val hex = try {
            val body = response.body?.string()
            val json = body?.let { SafeJson.parseObject(it) }
            if (json != null && json.has("data")) json.getString("data") else null
        } catch (e: Exception) {
            null
        }
        if (hex.isNullOrEmpty()) {
            throw unverifiedPrevTx()
        }
        return hex
    }

    /**
     * Same refusal for every closed failure in [verifyPrevTx]. The text
     * is the resource, so a log of the exception and any UI that shows
     * [ComposeException.message] stay on that sentence.
     */
    private fun unverifiedPrevTx(
        cause: Exception? = null,
        dojoUnreachable: Boolean = false,
    ): ComposeException {
        val failure = PrevTxException(dojoUnreachable, unverifiedPrevTxMessage())
        if (cause != null) failure.initCause(cause)
        return failure
    }

    private fun unverifiedPrevTxMessage(): String =
        KoinJavaComponent.get(Context::class.java)
            .getString(R.string.send_error_prev_tx_unverified)


    private fun getAccount(pubkeyStr: String? = null): HD_Account? {
        //TODO: check what this method is used for and if we can make selectPubkeyModel a list of deposit pubs
        var pubKey = this.selectPubKeyModel[0]?.pubKey;
        if (pubkeyStr != null)
            pubKey = pubkeyStr
        return when (this.selectPubKeyModel[0]?.type) {
            AddressTypes.BIP44 -> {
                return HD_Account(SentinelState.getNetworkParam(), pubKey, "", 0);
            }
            AddressTypes.BIP49 -> {
                return HD_Account(SentinelState.getNetworkParam(), pubKey, "", 0)
            }
            AddressTypes.BIP84 -> {
                return HD_Account(SentinelState.getNetworkParam(), pubKey, "", 0)
            }
            AddressTypes.ADDRESS -> {
                return null;
            }
            else -> null
        }
    }

    private fun getNextChangeAddress(accountIdx: Long = 0L, toAddrType: String = ""): String? {
        val pubKey = this.selectPubKeyModel[0];
        changeIndex = pubKey?.change_index!!
        val account = getAccount()

        return when (this.selectPubKeyModel[0]?.type) {
            AddressTypes.BIP44 -> {
                val address = account?.change?.getAddressAt(changeIndex!!)
                changeECKey = address?.ecKey
                address?.addressString
            }
            AddressTypes.BIP49 -> {
                val address = account?.change?.getAddressAt(changeIndex!!)
                changeECKey = address?.ecKey
                val p2shP2wpkH = P2SH_P2WPKH(changeECKey?.pubKey, SentinelState.getNetworkParam())
                p2shP2wpkH.addressAsString
            }
            AddressTypes.BIP84 -> {
                val address = account?.getChain(1)?.getAddressAt(changeIndex!!)
                val ecKey = address?.ecKey
                var changeAddress = ""
                changeECKey = address?.ecKey
                val segwitAddress = SegwitAddress(ecKey?.pubKey, SentinelState.getNetworkParam())
                if (accountIdx == 2147483646L && toAddrType == "P2SH") {
                    changeAddress = segwitAddress.address.toString()
                }
                else if (accountIdx == 2147483646L && toAddrType == "P2PKH") {
                    changeAddress = address!!.address.toString()
                }
                else {
                    changeAddress = segwitAddress.bech32AsString
                }
                changeAddress
            }
            AddressTypes.ADDRESS -> {
                pubKey.pubKey
            }
            else -> ""
        }
    }

    fun getPSBT(): PSBT? {
        return psbt;
    }

    /**
     * Output script [SendFactory] would put on the wire for [address].
     * Matching this against [org.bitcoinj.core.Transaction.getOutputs] is what
     * keeps the change derivation on the change output whatever the output order.
     */
    private fun scriptForAddress(address: String): ByteArray = outputScriptFor(address)

    /**
     * Test seam, inert (0) in production: added to the spend-all
     * remainder so a test can drive the refusal the invariant exists for.
     */
    @VisibleForTesting
    internal var remainderDriftForTest: Long = 0L

    companion object {
        private const val TAG = "TransactionComposer"

        /**
         * The output script [address] pays on the wire. An address that
         * does not decode throws (callers treat that as a refusal).
         */
        internal fun outputScriptFor(address: String): ByteArray {
            val params = SentinelState.getNetworkParam()
            return if (FormatsUtil.isValidBech32(address)) {
                Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
            } else {
                ScriptBuilder.createOutputScript(
                    Address.fromBase58(params, address)
                ).program
            }
        }

        /**
         * #635: two addresses are the same destination when they pay the
         * same output script - whatever the casing or encoding of the
         * string. Receivers are keyed by script, so this is the question
         * that matters; a string compare answered a different one.
         */
        internal fun sameOutputScript(a: String, b: String): Boolean =
            outputScriptFor(a).contentEquals(outputScriptFor(b))

        /** Prev txs kept per Send screen. A max send of more coins refetches the rest. */
        internal const val PREV_TX_CACHE_MAX = 500

        /**
         * #612: answers that mean the Dojo could not serve the request
         * right now (login, rate limit, server or gateway trouble), as
         * opposed to answering about the transaction itself.
         */
        internal fun isDojoUnavailableStatus(code: Int): Boolean =
            code == 401 || code == 403 || code == 408 || code == 429 || code >= 500
    }

}

/**
 * #477: the script the wallet itself derives for an input's path, per the
 * account type - P2PKH for 44, P2SH-P2WPKH for 49, P2WPKH for 84. This is
 * the independent side of the prev-tx script agreement check: it is derived
 * from the wallet's own model and keys, never from the Dojo payload. Null
 * for an unknown purpose or a missing derivation - callers fail closed.
 */
internal fun derivedInputScript(
    purpose: Int,
    addressString: String?,
    ecKey: ECKey?,
    params: NetworkParameters
): ByteArray? = when (purpose) {
    44 -> addressString?.let {
        ScriptBuilder.createOutputScript(Address.fromBase58(params, it)).program
    }
    49 -> ecKey?.let { key ->
        val address = P2SH_P2WPKH(key.pubKey, params).addressAsString
        ScriptBuilder.createOutputScript(Address.fromBase58(params, address)).program
    }
    84 -> ecKey?.let { key ->
        val address = SegwitAddress(key.pubKey, params).bech32AsString
        Bech32UtilGeneric.getInstance().computeScriptPubKey(address, params)
    }
    else -> null
}