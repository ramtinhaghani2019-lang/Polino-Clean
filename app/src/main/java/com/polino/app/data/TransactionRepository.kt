package com.polino.app.data

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.polino.app.sms.*
import androidx.room.Room
import androidx.room.withTransaction
import java.util.UUID

internal enum class PaymentResult { APPLIED, STALE, MISSING, INVALID }

internal class TransactionRepository(context: Context) {
    private val appContext = context.applicationContext
    private val database = Room.databaseBuilder(
        appContext, PolinoDatabase::class.java, "polino_db"
    ).addMigrations(
        PolinoDatabase.MIGRATION_1_2,
        PolinoDatabase.MIGRATION_2_3,
        PolinoDatabase.MIGRATION_3_4,
        PolinoDatabase.MIGRATION_4_5,
        PolinoDatabase.MIGRATION_5_6,
        PolinoDatabase.MIGRATION_6_7,
        PolinoDatabase.MIGRATION_7_8,
        PolinoDatabase.MIGRATION_8_9,
        PolinoDatabase.MIGRATION_9_10,
        PolinoDatabase.MIGRATION_10_11,
        PolinoDatabase.MIGRATION_11_12,
        PolinoDatabase.MIGRATION_12_13,
        PolinoDatabase.MIGRATION_13_14,
        PolinoDatabase.MIGRATION_14_15,
        PolinoDatabase.MIGRATION_15_16,
        PolinoDatabase.MIGRATION_16_17,
        PolinoDatabase.MIGRATION_17_18,
        PolinoDatabase.MIGRATION_18_19,
        PolinoDatabase.MIGRATION_19_20,
        PolinoDatabase.MIGRATION_20_21,
        PolinoDatabase.MIGRATION_21_22,
        PolinoDatabase.MIGRATION_22_23,
        PolinoDatabase.MIGRATION_23_24
    ).build()
    private fun hasSmsReadPermission() = ContextCompat.checkSelfPermission(
        appContext,Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    private fun smsCoordinator() = SmsIngestionCoordinator(database,SmsProductionIdentityAccess,
        ContentResolverSmsSource(appContext.contentResolver))

    internal fun smsWorkflow() = SmsWorkflow(database,smsCoordinator(),::hasSmsReadPermission) {
        discoverSmsAddresses(appContext.contentResolver)
    }

    internal suspend fun ingestVerifiedLiveSms(parts: List<SmsLivePart>): SmsCoordinatorResult =
        if (!hasSmsReadPermission()) SmsCoordinatorResult.Blocked(SmsCoordinatorBlock.Provider(SmsAdapterFailure.DENIED))
        else smsCoordinator().ingestLive(parts)

    // Receiver owns its short-lived independent repository; Compose repositories are not closed by it.
    internal fun closeReceiverRepository() { database.close() }

    suspend fun captureManualBackupV3(budgets: BudgetRepository): CompleteBackupV3 =
        database.withTransaction {
            CompleteBackupV3(readPrimaryRowsInTransactionV3(database), budgets.snapshotV3())
        }

    suspend fun captureManualBackupV4(budgets: BudgetRepository): CompleteBackupV4 =
        database.withTransaction {
            CompleteBackupV4(CompleteBackupV3(readPrimaryRowsInTransactionV3(database), budgets.snapshotV3()),
                readProvenanceInTransaction(database))
        }

    suspend fun reviewPrimaryV3(input: PrimaryBackupSnapshotV3, provenance: List<SmsProvenanceRecord>? = null) =
        V3PrimaryMergePlan.review(database, input, provenance)

    /** Old formats can replace unprotected legacy rows only. Guard before ANY primary write. */
    suspend fun applyLegacyPrimary(accepted: BackupImport.Accepted): List<V3MergeIssue> = database.withTransaction {
        val backup = accepted.data
        val guard = assessProvenanceMerge(dao.getAll(), readProvenanceInTransaction(database),
            backup.transactions.map { it.toEntity() }, null)
        if (!guard.accepted) return@withTransaction provenanceMergeIssues(guard)
        if (accepted.format == BackupFormat.V2) {
            backup.accounts.forEach { upsertAccount(it) }
            backup.accountSmsSenders.forEach { upsertAccountSmsSender(it) }
        }
        backup.transactions.filter { it.id !in guard.protectedLedgerNoOps }.forEach { upsert(it) }
        if (accepted.format == BackupFormat.V2) {
            backup.categories.forEach { addCategory(it.name, it.isIncome) }
            backup.recurring.forEach { addRecurring(it) }
            backup.goals.forEach { addGoal(it) }
            backup.installments.forEach { addInstallment(it) }
            backup.plans.forEach { addPlan(it) }
            backup.notes.forEach { addNote(it) }
        }
        emptyList()
    }
    suspend fun applyPrimaryV3(plan: V3PrimaryMergePlan) = plan.apply(database)
    suspend fun reviewBudgetsV3(budgets: BudgetRepository, input: List<BudgetEntity>) =
        budgets.reviewV3(database, input)
    suspend fun applyBudgetsV3(budgets: BudgetRepository, plan: V3BudgetMergePlan) =
        budgets.applyV3(database, plan)

    private val dao = database.transactionDao()
    private val accountDao = database.accountDao()
    private val categoryDao = database.categoryDao()
    private val recurringDao = database.recurringDao()
    private val goalDao = database.goalDao()
    private val installmentDao = database.installmentDao()
    private val debtDao = database.debtDao()
    private val taskDao = database.taskDao()
    private val eventDao = database.eventDao()
    private val assetDao = database.assetDao()
    private val smsPatternDao = database.smsPatternDao()
    private val chequeReminderDao = database.chequeReminderDao()
    private val accountSmsSenderDao = database.accountSmsSenderDao()
    private val planDao = database.planDao()
    private val noteDao = database.noteDao()
    private val budgetDao = Room.databaseBuilder(
        appContext, BudgetDatabase::class.java, "polino_budgets_db"
    ).build().budgetDao()
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    suspend fun getAll(): List<MoneyTransaction> =
        dao.getAll().map { it.toDomain() }

    /** Read actual choices only; never bootstrap accounts or categories from the entry form. */
    suspend fun readManualEntryChoices(): ManualEntryChoices = database.withTransaction {
        ManualEntryChoices(accountDao.getAll(), categoryDao.getAll())
    }

    suspend fun saveReviewedManualEntry(input: ReviewedManualEntry): ManualEntrySaveResult =
        insertReviewedManualEntry(database,input)

    /** Shared transaction-edit/copy dialog; authoritative guarded write only. */
    suspend fun saveReviewedTransaction(input:ReviewedTransactionWrite):ReviewedTransactionStatus =
        applyReviewedTransactionWrite(database,input)

    suspend fun upsert(transaction: MoneyTransaction) {
        dao.upsert(transaction.toEntity())
    }

    suspend fun delete(id: String) {
        dao.deleteById(id)
    }

    /** Home/History immutable reviewed deletion; legacy callers retain their existing route. */
    suspend fun deleteReviewedTransaction(expected:MoneyTransaction):ReviewedTransactionDeleteStatus =
        applyReviewedTransactionDelete(database,expected)

    /** حساب‌ها؛ اگر جدول خالی باشد حساب «اصلی» ساخته می‌شود. */
    suspend fun getAccounts(): List<AccountEntity> {
        val existing = accountDao.getAll()
        if (existing.isNotEmpty()) return existing
        val main = AccountEntity("main", "اصلی")
        accountDao.upsert(main)
        return listOf(main)
    }

    /** درج یا جایگزینی حساب با شناسه مشخص (برای بازیابی پشتیبان). */
    suspend fun upsertAccount(account: AccountEntity) = accountDao.upsert(account)

    suspend fun addAccount(name: String, bankName: String? = null): AccountEntity {
        val account = AccountEntity(
            UUID.randomUUID().toString(),
            name,
            bankName?.ifBlank { null }
        )
        accountDao.upsert(account)
        return account
    }

    /**
     * تغییر نام و نام بانک حساب؛ شناسه حساب ثابت می‌ماند پس همه
     * تراکنش‌ها، بودجه‌ها و اهدافش سر جایشان می‌مانند. نام تکراری یا
     * خالی رد می‌شود؛ تغییر نام به همان نام فعلی موفقِ بی‌اثر است.
     * نام بانک خالی یعنی بدون بانک.
     */
    suspend fun renameAccount(id: String, newName: String, newBankName: String?): Boolean {
        if (newName.isBlank()) return false
        val all = accountDao.getAll()
        val current = all.firstOrNull { it.id == id } ?: return false
        if (current.name == newName && current.bankName == newBankName) return true
        if (all.any { it.id != id && it.name == newName }) return false
        accountDao.upsert(current.copy(name = newName, bankName = newBankName))
        return true
    }

    /** Read/review only. Account deletion never transfers rows, detaches senders or seeds a fallback. */
    suspend fun reviewAccountDeletion(account: AccountEntity): AccountDeletionDecision =
        reviewEmptyAccountDeletion(database, account)

    /** Explicitly confirmed exact empty account; authoritative re-read and DELETE are one transaction. */
    suspend fun deleteReviewedAccount(review: AccountDeletionDecision): AccountDeletionDecision =
        deleteReviewedEmptyAccount(database, review)

    /** همه اتصال‌های سرشماره پیامک به حساب‌ها (مرتب بر اساس حساب و فرستنده). */
    suspend fun getAccountSmsLinks(): List<AccountSmsSenderEntity> =
        accountSmsSenderDao.getAll()

    /** سرشماره‌های متصل به یک حساب. */
    suspend fun getAccountSmsSenders(accountId: String): List<AccountSmsSenderEntity> =
        accountSmsSenderDao.getForAccount(accountId)

    /** اتصال یک سرشماره به یک حساب؛ سرشماره خالی رد می‌شود. */
    suspend fun addAccountSmsSender(accountId: String, sender: String): Boolean {
        val trimmed = sender.trim()
        if (trimmed.isEmpty()) return false
        return database.withTransaction {
            if (accountDao.getAll().none { it.id == accountId }) return@withTransaction false
            // One primary write transaction serializes existence and link creation
            // against reviewed empty-account deletion.
            accountSmsSenderDao.upsert(AccountSmsSenderEntity(accountId, trimmed))
            true
        }
    }

    /** قطع اتصال یک سرشماره از یک حساب. */
    suspend fun removeAccountSmsSender(accountId: String, sender: String) {
        accountSmsSenderDao.deleteByAccountAndSender(accountId, sender)
    }

    /** درج یا جایگزینی اتصال سرشماره (برای بازیابی پشتیبان). */
    suspend fun upsertAccountSmsSender(link: AccountSmsSenderEntity) {
        if (link.sender.isBlank()) return
        accountSmsSenderDao.upsert(link)
    }

    /** دسته‌ها؛ اگر جدول خالی باشد دسته‌های پیش‌فرض ساخته می‌شوند. */
    suspend fun getCategories(): List<CategoryEntity> {
        val existing = categoryDao.getAll()
        if (existing.isNotEmpty()) return existing
        DEFAULT_CATEGORIES.forEach { categoryDao.upsert(it) }
        return categoryDao.getAll()
    }

    /**
     * افزودن دسته؛ نام تکراری رد می‌شود. اگر parentId داده شود، والد
     * باید دسته اصلیِ موجود باشد و نوع زیردسته از والد به ارث می‌رسد؛
     * زیردسته نمی‌تواند خودش والد شود.
     */
    suspend fun addCategory(
        name: String,
        isIncome: Boolean,
        isInvestment: Boolean = false,
        parentId: String? = null
    ): Boolean {
        val all = categoryDao.getAll()
        if (all.any { it.name == name }) return false
        if (parentId != null) {
            val parent = all.firstOrNull { it.name == parentId } ?: return false
            if (parent.parentId != null) return false
            categoryDao.upsert(
                CategoryEntity(name, parent.isIncome, parent.isInvestment, parentId)
            )
        } else {
            categoryDao.upsert(CategoryEntity(name, isIncome, isInvestment, null))
        }
        return true
    }

    /**
     * حذف دسته؛ تراکنش‌هایش به «سایر» منتقل و بودجه‌هایش حذف می‌شوند.
     * «سایر» خودش حذف نمی‌شود. دسته اصلی‌ای که هنوز زیردسته دارد
     * حذف نمی‌شود تا زیردسته‌هایش اول حذف شوند.
     */
    suspend fun deleteCategory(name: String): Boolean {
        if (!canDeleteCategory(name)) return false
        if (categoryDao.getAll().any { it.parentId == name }) return false
        dao.reassignCategory(name, FALLBACK_CATEGORY)
        recurringDao.renameCategory(name, FALLBACK_CATEGORY)
        budgetDao.deleteForCategory(name)
        categoryDao.deleteByName(name)
        return true
    }

    /**
     * تغییر نام دسته؛ تراکنش‌ها، بودجه‌ها و قاعده‌های تکرارشونده‌اش با
     * نام جدید ادامه می‌دهند و نوع دسته (هزینه/درآمد/سرمایه‌گذاری)
     * حفظ می‌شود. اگر دسته اصلی باشد، زیردسته‌هایش هم به نام جدید
     * وصل می‌شوند. «سایر» قابل تغییرنام نیست چون نقطه اتکای حذف
     * دسته‌هاست؛ نام تکراری یا خالی رد می‌شود.
     */
    suspend fun renameCategory(oldName: String, newName: String): Boolean {
        if (newName.isBlank() || oldName == FALLBACK_CATEGORY) return false
        if (oldName == newName) return true
        val all = categoryDao.getAll()
        val current = all.firstOrNull { it.name == oldName } ?: return false
        if (all.any { it.name == newName }) return false
        categoryDao.upsert(
            CategoryEntity(
                newName,
                current.isIncome,
                current.isInvestment,
                current.parentId,
                current.iconKey,
                current.colorArgb
            )
        )
        dao.reassignCategory(oldName, newName)
        budgetDao.renameCategory(oldName, newName)
        recurringDao.renameCategory(oldName, newName)
        categoryDao.reassignParent(oldName, newName)
        categoryDao.deleteByName(oldName)
        return true
    }

    /**
     * تغییر سبک دسته (آیکون و رنگ شاخص)؛ نام، نوع و والد دسته دست
     * نمی‌خورند. کلید آیکون ناشناخته یا رنگ صفر به معنی «بدون سبک
     * شخصی» است و رفتار قبلی برمی‌گردد.
     */
    suspend fun updateCategoryStyle(
        name: String,
        iconKey: String,
        colorArgb: Long
    ): Boolean {
        val current = categoryDao.getAll().firstOrNull { it.name == name } ?: return false
        categoryDao.upsert(current.copy(iconKey = iconKey, colorArgb = colorArgb))
        return true
    }

    /**
     * تغییر نوع و والد دسته؛ نام و سبک دست نمی‌خورند و پرچم‌های نوع
     * همیشه از یک نوع واحد ساخته می‌شوند تا از هم جدا نیفتند. چون
     * تراکنش‌ها با نام دسته ذخیره می‌شوند، تغییر نوع/والد در گزارش‌ها
     * و فهرست‌ها برای تراکنش‌های قبلی هم اعمال می‌شود؛ واسط کاربری
     * پیش از ذخیره، شمار تراکنش‌های درگیر را در دیالوگ تأیید نشان
     * می‌دهد. والد نامعتبر (خود دسته، نواده، غیراصلی، ناهم‌نوع، یا
     * وقتی دسته زیردسته دارد) رد می‌شود و «سایر» نوع/والدش عوض نمی‌شود.
     */
    suspend fun updateCategoryTypeAndParent(
        name: String,
        type: CategoryType,
        parentId: String?
    ): Boolean {
        if (name == FALLBACK_CATEGORY) return false
        val all = categoryDao.getAll()
        val current = all.firstOrNull { it.name == name } ?: return false
        if (!isValidParent(all, name, type, parentId)) return false
        val (isIncome, isInvestment) = typeFlags(type)
        categoryDao.upsert(
            current.copy(isIncome = isIncome, isInvestment = isInvestment, parentId = parentId)
        )
        return true
    }

    suspend fun getRecurring(): List<RecurringEntity> = recurringDao.getAll()

    /** Home startup only: authoritative due-rule processing, no separate marker write. */
    suspend fun materializeDueRecurring(currentYearMonth:String):RecurringMaterializationResult =
        materializeRecurringStartup(database,currentYearMonth)

    /** Dedicated reviewed forms; old restore/fixture APIs below deliberately remain separate. */
    suspend fun saveReviewedDebt(input: ReviewedDebtWrite): AccountWriterResult = writeReviewedDebt(database,input)
    suspend fun saveReviewedGoal(input: ReviewedGoalWrite): AccountWriterResult = writeReviewedGoal(database,input)
    suspend fun saveReviewedAsset(input: ReviewedAssetWrite): AccountWriterResult = writeReviewedAsset(database,input)

    suspend fun addRecurring(item: RecurringEntity) = recurringDao.upsert(item)

    suspend fun updateRecurring(item: RecurringEntity) = recurringDao.upsert(item)

    suspend fun deleteRecurring(id: String) = recurringDao.deleteById(id)

    suspend fun getGoals(): List<GoalEntity> = goalDao.getAll()

    suspend fun addGoal(item: GoalEntity) = goalDao.upsert(item)

    suspend fun deleteGoal(id: String) = goalDao.deleteById(id)

    suspend fun getInstallments(): List<InstallmentEntity> = installmentDao.getAll()

    suspend fun addInstallment(item: InstallmentEntity) = installmentDao.upsert(item)

    suspend fun createNewInstallment(item: InstallmentEntity): NewFinanceWriteResult =
        writeNewInstallment(database, item)

    suspend fun createReviewedDongiShare(reviewed: ReviewedDongiShare): NewFinanceWriteResult =
        writeReviewedDongi(database, reviewed)

    suspend fun deleteInstallment(id: String) = installmentDao.deleteById(id)
    suspend fun deleteReviewedInstallment(expected:InstallmentEntity):ReviewedObligationDeleteStatus =
        applyReviewedInstallmentDelete(database,expected)

    suspend fun getDebts(): List<DebtEntity> = debtDao.getAll()

    suspend fun addDebt(item: DebtEntity) = debtDao.upsert(item)

    suspend fun deleteDebt(id: String) = debtDao.deleteById(id)
    suspend fun deleteReviewedDebt(expected:DebtEntity):ReviewedObligationDeleteStatus =
        applyReviewedDebtDelete(database,expected)

    suspend fun getTasks(): List<TaskEntity> = taskDao.getAll()

    suspend fun addTask(item: TaskEntity) = taskDao.upsert(item)

    suspend fun deleteTask(id: String) = taskDao.deleteById(id)

    suspend fun toggleTaskDone(item: TaskEntity) =
        taskDao.upsert(item.copy(done = !item.done))

    suspend fun getPlans(): List<PlanEntity> = planDao.getAll()

    suspend fun addPlan(item: PlanEntity) = planDao.upsert(item)

    suspend fun deletePlan(id: String) = planDao.deleteById(id)

    suspend fun togglePlanDone(item: PlanEntity) =
        planDao.upsert(item.copy(done = !item.done))

    suspend fun getNotes(): List<NoteEntity> = noteDao.getAll()

    suspend fun addNote(item: NoteEntity) = noteDao.upsert(item)

    suspend fun deleteNote(id: String) = noteDao.deleteById(id)

    suspend fun getCheques(): List<ChequeReminderEntity> = chequeReminderDao.getAll()

    suspend fun addCheque(item: ChequeReminderEntity) = chequeReminderDao.upsert(item)

    suspend fun deleteCheque(id: String) = chequeReminderDao.deleteById(id)

    suspend fun settleCheque(item: ChequeReminderEntity) {
        if (item.settled) return
        chequeReminderDao.upsert(item.copy(settled = true))
    }

    suspend fun getEvents(): List<EventEntity> = eventDao.getAll()

    suspend fun addEvent(item: EventEntity) = eventDao.upsert(item)

    suspend fun deleteEvent(id: String) = eventDao.deleteById(id)

    suspend fun getAssets(): List<AssetEntity> = assetDao.getAll()

    suspend fun addAsset(item: AssetEntity) = assetDao.upsert(item)

    suspend fun deleteAsset(id: String) = assetDao.deleteById(id)

    suspend fun getPatterns(): List<SmsPatternEntity> = smsPatternDao.getAll()

    suspend fun addPattern(item: SmsPatternEntity) = smsPatternDao.upsert(item)

    suspend fun deletePattern(id: String) = smsPatternDao.deleteById(id)

    /**
     * The caller's snapshot is the expected state, never the source of the ledger.
     * Re-read inside Room's write transaction; both writes commit or both roll back.
     */
    suspend fun settleDebt(item: DebtEntity): PaymentResult = database.withTransaction {
        val current = debtDao.getById(item.id) ?: return@withTransaction PaymentResult.MISSING
        if (current != item || current.settled) return@withTransaction PaymentResult.STALE
        if (current.amount <= 0L) return@withTransaction PaymentResult.INVALID

        debtDao.upsert(current.copy(settled = true))
        dao.insertPayment(
            TransactionEntity(
                id = UUID.randomUUID().toString(),
                title = "تسویه: ${current.personName}",
                amount = current.amount,
                income = current.isReceivable,
                category = "سایر",
                dateMillis = System.currentTimeMillis(),
                accountId = current.accountId,
                note = ""
            )
        )
        PaymentResult.APPLIED
    }

    /**
     * A stale tap cannot pay the same installment twice. A fresh snapshot
     * from the committed state can pay the next installment in sequence.
     */
    suspend fun payInstallment(item: InstallmentEntity): PaymentResult = database.withTransaction {
        val current = installmentDao.getById(item.id) ?: return@withTransaction PaymentResult.MISSING
        if (current != item || current.paidCount >= current.monthCount) {
            return@withTransaction PaymentResult.STALE
        }
        if (current.paidCount < 0 || current.monthCount <= 0 || current.installmentAmount <= 0L) {
            return@withTransaction PaymentResult.INVALID
        }

        installmentDao.upsert(current.copy(paidCount = current.paidCount + 1))
        dao.insertPayment(
            TransactionEntity(
                id = UUID.randomUUID().toString(),
                title = "قسط: ${current.title}",
                amount = current.installmentAmount,
                income = false,
                category = "سایر",
                dateMillis = System.currentTimeMillis(),
                accountId = current.accountId,
                note = ""
            )
        )
        PaymentResult.APPLIED
    }

    /**
     * مهاجرت یک‌بارمصرف از JSON قدیمی SharedPreferences به Room.
     * JSON قدیمی دست نمی‌خورد و به‌عنوان پشتیبان باقی می‌ماند؛
     * نشان پایان فقط پس از ثبت امن و تأیید منبع ذخیره می‌شود؛ تکرار دقیق بی‌اثر است.
     */
    suspend fun migrateIfNeeded(): LegacyMigrationResult =
        migrateLegacyLocal(database, SharedPrefsLegacyLocalState(prefs))

    suspend fun legacySourceUnconfirmed(): Boolean =
        legacyLocalSourceUnconfirmed(SharedPrefsLegacyLocalState(prefs))

    /**
     * بذر یک‌بارمصرف الگوهای پیش‌فرض پیامک بانکی (مرحله ۱۲۰): فقط
     * الگوهایی که شناسه‌شان در جدول نیست درج می‌شوند؛ الگوی دستی
     * کاربر با همان فرستنده هرگز بازنویسی یا حذف نمی‌شود. پرچم از
     * اجرای دوباره جلوگیری می‌کند؛ تعداد درج‌شده برمی‌گردد.
     */
    suspend fun seedDefaultSmsPatternsOnce(): Int {
        if (prefs.getBoolean(KEY_SMS_PATTERN_SEEDS_V1, false)) return 0
        val missing = missingDefaultSmsPatterns(
            runCatching { getPatterns() }.getOrDefault(emptyList())
        )
        missing.forEach { addPattern(it) }
        prefs.edit().putBoolean(KEY_SMS_PATTERN_SEEDS_V1, true).apply()
        return missing.size
    }

    private companion object {
        const val PREFS = "polino_finance_v1"
        const val KEY_SMS_PATTERN_SEEDS_V1 = "sms_pattern_seeds_v1"
    }
}
