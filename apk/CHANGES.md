# ADCB Tracker

Source code lives in `android/` (Kotlin + Jetpack Compose). Build with
`cd android && ./gradlew assembleRelease` (needs a `keystore.properties` with the signing key).

## v2.10.1 (2027-01-03)
- Much simpler budget screen: one list of what is left per category, adding up to the remaining budget. Bills, big
  payments and options are behind "Show". Home shows this list instead of a second "By category" card.
- "Safe to spend per day" is again the remaining budget divided by the days left.

## v2.10.0 (2027-01-02)
- Smart plan: shares the cycle budget between categories from your own history, always adds up to the budget and
  recalculates on every purchase, budget change and new cycle. Works on the phone only, without internet.
- Finds regular bills, sets money aside for big payments, suggests last year's yearly payments, and moves money
  between categories when one goes over. Amounts can be fixed per category. Optional alerts.
- Categories with a separate budget (Education by default) no longer count in the budget, here or on the dashboard.

## v2.9.0 (2026-12-28)
- "Allow Dot to make changes" switch (off by default): create and rename categories, move one or all of a
  merchant's transactions (optionally future ones), add manual expenses, set the budget. Preview and confirm
  each change; change history; edits made on the phone are never overwritten. No deleting.

## v2.8.0 (2026-12-28)
- View-only web dashboard at `/dashboard` for Dot (ChatGPT): billing cycles, budget, categories, search.
- "Dot dashboard" card in Settings: one-time sign-in code and revoke. "Connect to Muse" is now "Online copy".

## v2.7.0 (2026-12-28)
- Optional "Connect to Muse": a small API (see `server/`, live at adcb-tracker-muse.vercel.app) that Meta's Muse agent can read and make safe
  changes through. Off by default. SMS texts, card numbers and the credit limit are never uploaded.

## v2.6.0 (2026-12-24)
- Foreign purchases are converted to AED in every total. The charge is read from the drop in the
  available limit when plausible, otherwise estimated with editable rates (Settings › Exchange rates).
- The parser accepts any ISO currency; unlisted ones used to store the available limit as the amount.
  Existing rows are re-read and corrected on start.
- Recognises "Credit Card XXX1332 used for ..." (without "was") and imports skipped ones once after updating.
- ADCB's foreign transaction fee (e.g. +2.99%) is added when the alert mentions it.
- Refunds/reversals are subtracted from all totals and labelled.
- Airbnb and order reference codes no longer create a new merchant each time.
- SMS import lists messages that look like spending but could not be read.

## v2.5.1 (2026-10-04)
- Fix: Daily pace readout lost its amounts at large font sizes; values now sit on their own line.
- Projection explanation folded behind an ⓘ (tap the title or amount to show it).
- Projection now also expects your typical big purchases (from the last 3 cycles) that haven't
  happened yet this cycle, so recurring large bills aren't left out.

## v2.5.0 (2026-10-04)
- New adaptive app icon (glass card + glowing trend line, themed-icon support).
- Tap any transaction anywhere (day sheet, Home, Insights, Expenses) to open an edit sheet:
  pick a category for just that transaction or for every transaction from the merchant, or delete it.
- Tap a category (Home/Insights) to list its transactions for the cycle; Home shows a
  "N transactions need a category" shortcut. Merchants tab has search and a chip picker.
- Statement projection: spent so far + usual daily spend × days left, where one-off purchases
  at or above the large-expense threshold are not extrapolated and the pace is blended with the
  last 3 cycles. The card explains the numbers.
- Cycle budget with "safe to spend per day"; available credit on Home.
- Large-expense phone notifications (toggle in Settings) and a home-screen widget.
- Fixed truncated "Previous" readout on the Daily pace chart, overlapping nav labels and the
  cramped projection row. "Transactions" tab renamed "Expenses".

## v2.4.0 (2026-10-01)
- **Billing cycle**: Home and Insights follow the card statement period instead of calendar
  months. Default start day is the 24th; change it in Settings › Billing cycle (1 = calendar months).
- **Interactive spending calendar** (Insights): tap any day to open a sheet with that day's total,
  category split and every transaction; arrows step to the previous/next day.
- **Daily spending**: Home shows Today / Yesterday / This week tiles and a list of the last 14 days
  (tap a day for details). Transactions are grouped by day with each day's total.
- Daily pace chart is touch-interactive; cycle history bars jump to that cycle.
- Merchant parsing fix from v2.3.3-fix (ADCB's "Available limit" wording) carried over.

## v2.3.3-fix
ADCB changed its SMS wording from `... CITY-AE. Avl.Cr.limit is AED...` to
`... CITY-AE. Available limit AED...`; the merchant regex required `Avl.` and so every new
alert was saved as "Unknown Merchant". Fixed by ending the merchant at the first ". ".
