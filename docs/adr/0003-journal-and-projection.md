# 0003 · Journal and projection

**Status** Accepted

An operation opens a journal, appends entries and seals it in one transaction. A deferred PostgreSQL constraint trigger checks the sealed flag, entry count and balance per currency at commit. Update and delete triggers guard committed journals and entries. Truncation is rejected. A reversal has a unique reference to the original and the trigger compares the multiset of its inverted entries to that original.

The account projection stores posted and held minor units for fast reads. The application changes the posted balance with the journal and changes reserved funds with the hold state in one transaction. Domain checks and database wallet constraints protect funds reserved by other holds. Release and expiry update only the reservation. Capturing a reservation releases its hold and posts the matching journal atomically. A full linked reversal applies the same funds checks as other postings.

Computing balances on each request would avoid a stored projection but would make the cost of checking funds grow with history. Reconciliation computes journal totals by account normal side and active reservations directly, in one PostgreSQL statement snapshot. An operator can use its mismatch report to investigate direct database changes or projection faults. The API leaves repair to a separately designed operational process.
