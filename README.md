# ING Statement Converter

Converts an ING Bank Romania statement export ("Extras de cont", CSV) into a clean CSV with one row per transaction, ready to import into budgeting apps or spreadsheets.

## Why

ING's CSV export is built for printing, not importing:

- one transaction is spread over several rows
- the account holder's details and page headers repeat on every page
- columns shift between pages
- dates use Romanian month names (`01 noiembrie 2026`)
- amounts use decimal commas (`1.100,00`)

Most budgeting apps can't read it as-is.

## Output

```csv
Date,Description,Amount,Type,Status
2026-11-01,LIDL RO 0825 RO Cluj Napoca,-23.98,Cumparare POS,booked
2026-11-03,Maria Exemplu,150.00,Incasare,booked
2026-11-10,Uber,-17.95,Pending,pending
```

- **Date:** ISO format (`yyyy-MM-dd`), so it can't be misread as month-first or day-first
- **Amount:** signed, dot decimal; spending is negative
- **Status:** `booked` or `pending`

After converting, it checks that opening balance − debits + credits equals the statement's closing balance.

## Usage

Requires Java 11 or newer. No dependencies.

```bash
java src/main/java/IngStatementConverter.java statement.csv [output.csv] [--anonymize] [--skip-pending]
```

| Option | Effect |
| --- | --- |
| `--anonymize` | Hides names of people in transfers and payment details |
| `--skip-pending` | Leaves out transactions not yet booked |

Without an output path, it writes `<input>_clean.csv` next to the input.

Try it with the fake statement in `sample/`:

```bash
java src/main/java/IngStatementConverter.java sample/sample_ing_statement.csv
```

## Privacy

- IBANs and long numbers (such as personal ID numbers that can appear in payment details) are always hidden in the output.
- The file in `sample/` is entirely made up.
- `.gitignore` blocks all other CSV files. **Never commit a real statement.**

## Limitations

- Tested against one ING export layout (November 2026).
- Pending transactions are treated as spending.
- If the debit/credit column can't be found, the converter guesses from the transaction type and prints a warning.