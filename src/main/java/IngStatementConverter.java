import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts an ING Bank Romania "Extras de cont" CSV export into a clean,
 * import-ready CSV: one row per transaction.
 *
 * Output columns: Date (yyyy-MM-dd), Description, Amount (signed, dot decimal), Type, Status
 *
 * Usage:
 *   java IngStatementConverter.java <input.csv> [output.csv] [--skip-pending] [--anonymize]
 */
public class IngStatementConverter {

    // ---------- model ----------

    static final class Txn {
        LocalDate date;
        String type = "";
        BigDecimal amount;           // always positive here
        boolean credit;
        boolean pending;
        String pendingMerchant = "";
        final Map<String, String> fields = new LinkedHashMap<>();
    }

    // ---------- patterns ----------

    static final Pattern DATE = Pattern.compile("^(\\d{1,2})\\s+(\\p{L}+)\\s+(\\d{4})$");
    static final Pattern AMOUNT = Pattern.compile("^-?(\\d{1,3}(\\.\\d{3})+|\\d+),\\d{2}$");
    static final Pattern FIELD_KEY = Pattern.compile("^[A-Z][A-Za-z ()'\\.]{0,34}$");
    static final Pattern IBAN = Pattern.compile("\\b[A-Z]{2}\\d{2}[A-Z]{4}[A-Z0-9]{10,24}\\b");
    static final Pattern LONG_NUMBER = Pattern.compile("\\d{8,}");

    static final Map<String, Integer> MONTHS = Map.ofEntries(
            Map.entry("ianuarie", 1), Map.entry("februarie", 2), Map.entry("martie", 3),
            Map.entry("aprilie", 4), Map.entry("mai", 5), Map.entry("iunie", 6),
            Map.entry("iulie", 7), Map.entry("august", 8), Map.entry("septembrie", 9),
            Map.entry("octombrie", 10), Map.entry("noiembrie", 11), Map.entry("decembrie", 12));

    // ---------- parser state ----------

    final List<Txn> txns = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
    BigDecimal openingBalance;
    BigDecimal closingBalance;

    private Txn current;
    private String lastKey;
    private int typeCol = 3, debitCol = 6, creditCol = 7;
    private boolean pendingSection;

    // ---------- main ----------

    public static void main(String[] args) throws IOException {
        String in = null, out = null;
        boolean skipPending = false, anonymize = false;
        for (String a : args) {
            if (a.equals("--skip-pending")) skipPending = true;
            else if (a.equals("--anonymize")) anonymize = true;
            else if (in == null) in = a;
            else out = a;
        }
        if (in == null) {
            System.err.println("Usage: java IngStatementConverter.java <input.csv> [output.csv] [--skip-pending] [--anonymize]");
            System.exit(1);
        }
        Path input = Path.of(in);
        Path output = out != null ? Path.of(out)
                : input.resolveSibling(input.getFileName().toString().replaceFirst("(?i)\\.csv$", "") + "_clean.csv");

        IngStatementConverter c = new IngStatementConverter();
        c.parse(parseCsv(readText(input)));
        Files.writeString(output, c.toCsv(skipPending, anonymize), StandardCharsets.UTF_8);
        c.printSummary(output);
    }

    // ---------- statement parsing ----------

    void parse(List<List<String>> rows) {
        for (List<String> row : rows) {
            if (row.stream().allMatch(s -> s.isBlank())) continue;
            String c0 = cell(row, 0);

            if (isHeader(row, "Debit")) {             // start of a statement page
                finish();
                pendingSection = false;
                int data = indexOf(row, "Data");
                int details = indexOf(row, "Detalii tranzactie");
                int debit = indexOf(row, "Debit");
                int credit = indexOf(row, "Credit");
                // Transaction cells sit one column left of their page headers.
                typeCol = details > 0 ? details - 1 : 3;
                debitCol = debit > 0 ? debit - 1 : -1;
                creditCol = credit > 0 ? credit - 1 : -1;
                if (data < 0) warnings.add("Header row without a 'Data' column.");
                continue;
            }
            if (isHeader(row, "Beneficiar")) {        // pending transactions block
                finish();
                pendingSection = true;
                continue;
            }

            Matcher dm = DATE.matcher(c0);
            if (dm.matches()) {
                finish();
                current = new Txn();
                current.date = parseDate(dm);
                if (pendingSection) readPendingRow(row);
                else readBookedRow(row);
                continue;
            }

            if (!c0.isEmpty()) {                      // account holder, address, balances...
                finish();
                String key = normalize(c0);
                if (key.startsWith("sold initial")) openingBalance = firstAmount(row);
                else if (key.startsWith("sold final")) closingBalance = firstAmount(row);
                continue;
            }

            String text = cell(row, typeCol);
            if (current != null && !current.pending && !text.isEmpty()) {
                addDetail(text);
            } else {
                finish();                             // signature/footer lines
            }
        }
        finish();
    }

    private void readBookedRow(List<String> row) {
        current.type = cell(row, typeCol);
        BigDecimal debit = parseAmount(cell(row, debitCol));
        BigDecimal credit = parseAmount(cell(row, creditCol));
        if (debit != null) {
            current.amount = debit;
        } else if (credit != null) {
            current.amount = credit;
            current.credit = true;
        } else {
            // Fallback: columns shifted unexpectedly. Take the only amount on the row.
            List<BigDecimal> found = amountsIn(row);
            if (found.size() == 1) {
                current.amount = found.get(0);
                current.credit = normalize(current.type).startsWith("incasare");
                warnings.add("Guessed debit/credit column for " + current.date + " " + current.type);
            } else {
                warnings.add("No amount found for " + current.date + " " + current.type + "; skipped.");
                current = null;
            }
        }
    }

    private void readPendingRow(List<String> row) {
        current.pending = true;
        current.type = "Pending";
        for (int i = 1; i < row.size(); i++) {
            String s = row.get(i).trim();
            if (!s.isEmpty() && parseAmount(s) == null) { current.pendingMerchant = s; break; }
        }
        List<BigDecimal> found = amountsIn(row);
        if (found.isEmpty()) {
            warnings.add("No amount found for pending transaction on " + current.date + "; skipped.");
            current = null;
        } else {
            current.amount = found.get(found.size() - 1);
        }
    }

    private void addDetail(String text) {
        int colon = text.indexOf(':');
        if (colon > 0 && FIELD_KEY.matcher(text.substring(0, colon).trim()).matches()) {
            lastKey = text.substring(0, colon).trim();
            current.fields.put(lastKey, text.substring(colon + 1).trim());
        } else if (lastKey != null) {
            // ING wraps long values onto the next row at a fixed width: join without a space.
            current.fields.merge(lastKey, text.trim(), String::concat);
        }
    }

    private void finish() {
        if (current != null) txns.add(current);
        current = null;
        lastKey = null;
    }

    // ---------- output ----------

    String toCsv(boolean skipPending, boolean anonymize) {
        StringBuilder sb = new StringBuilder("Date,Description,Amount,Type,Status\n");
        for (Txn t : txns) {
            if (skipPending && t.pending) continue;
            BigDecimal signed = t.credit ? t.amount : t.amount.negate();
            sb.append(t.date).append(',')
                    .append(csvField(description(t, anonymize))).append(',')
                    .append(signed.toPlainString()).append(',')
                    .append(csvField(t.type)).append(',')
                    .append(t.pending ? "pending" : "booked").append('\n');
        }
        return sb.toString();
    }

    static String description(Txn t, boolean anonymize) {
        if (t.pending) return clean(t.pendingMerchant);
        String merchant = t.fields.getOrDefault("Tranzactie la", "");
        String party = t.fields.getOrDefault("Beneficiar", t.fields.getOrDefault("Ordonator", ""));
        String details = t.fields.getOrDefault("Detalii", "");

        String desc;
        if (!merchant.isEmpty()) desc = merchant;
        else if (anonymize) desc = t.type;
        else desc = String.join(" - ", nonEmpty(party, details));
        if (desc.isBlank()) desc = t.type;
        return clean(desc);
    }

    /** Collapses whitespace and hides IBANs and long numbers such as ID or phone numbers. */
    static String clean(String s) {
        s = s.replaceAll("\\s+", " ").trim();
        s = IBAN.matcher(s).replaceAll("[IBAN]");
        return LONG_NUMBER.matcher(s).replaceAll("***");
    }

    void printSummary(Path output) {
        long booked = txns.stream().filter(t -> !t.pending).count();
        long pending = txns.size() - booked;
        BigDecimal debits = sum(false, false), credits = sum(true, false), pend = sum(false, true);

        System.err.println("Wrote " + output);
        System.err.println("Booked transactions: " + booked + " (debits " + debits + ", credits " + credits + ")");
        System.err.println("Pending transactions: " + pending + " (" + pend + ")");
        if (openingBalance != null && closingBalance != null) {
            BigDecimal computed = openingBalance.subtract(debits).add(credits);
            System.err.println("Balance check: opening " + openingBalance + " - debits + credits = " + computed
                    + "; statement closing balance " + closingBalance
                    + (computed.compareTo(closingBalance) == 0 ? "  OK" : "  MISMATCH"));
        }
        warnings.forEach(w -> System.err.println("Warning: " + w));
    }

    private BigDecimal sum(boolean credit, boolean pending) {
        return txns.stream().filter(t -> t.pending == pending && (pending || t.credit == credit))
                .map(t -> t.amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    // ---------- helpers ----------

    static LocalDate parseDate(Matcher m) {
        Integer month = MONTHS.get(normalize(m.group(2)));
        if (month == null) throw new IllegalArgumentException("Unknown month: " + m.group(2));
        return LocalDate.of(Integer.parseInt(m.group(3)), month, Integer.parseInt(m.group(1)));
    }

    static BigDecimal parseAmount(String s) {
        s = s.replace(" ", "").trim();
        if (!AMOUNT.matcher(s).matches()) return null;
        return new BigDecimal(s.replace(".", "").replace(',', '.'));
    }

    static List<BigDecimal> amountsIn(List<String> row) {
        List<BigDecimal> list = new ArrayList<>();
        for (int i = 1; i < row.size(); i++) {
            BigDecimal a = parseAmount(row.get(i));
            if (a != null) list.add(a);
        }
        return list;
    }

    static BigDecimal firstAmount(List<String> row) {
        List<BigDecimal> a = amountsIn(row);
        return a.isEmpty() ? null : a.get(0);
    }

    static boolean isHeader(List<String> row, String marker) {
        return indexOf(row, "Data") >= 0 && row.stream().anyMatch(s -> normalize(s).startsWith(normalize(marker)));
    }

    static int indexOf(List<String> row, String value) {
        for (int i = 0; i < row.size(); i++) if (normalize(row.get(i)).equals(normalize(value))) return i;
        return -1;
    }

    static String cell(List<String> row, int i) {
        return i >= 0 && i < row.size() ? row.get(i).trim() : "";
    }

    /** Lowercase, trimmed, without Romanian diacritics (both ş/ș and ţ/ț forms). */
    static String normalize(String s) {
        String n = Normalizer.normalize(s.trim().toLowerCase(), Normalizer.Form.NFD);
        return n.replaceAll("\\p{M}", "");
    }

    static List<String> nonEmpty(String... parts) {
        List<String> l = new ArrayList<>();
        for (String p : parts) if (p != null && !p.isBlank()) l.add(p);
        return l;
    }

    static String csvField(String s) {
        return s.matches(".*[,\"\\n\\r].*") ? '"' + s.replace("\"", "\"\"") + '"' : s;
    }

    /** Reads UTF-8, falling back to Windows-1250 (common for Romanian exports). */
    static String readText(Path p) throws IOException {
        byte[] bytes = Files.readAllBytes(p);
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            text = new String(bytes, Charset.forName("windows-1250"));
        }
        return text.startsWith("﻿") ? text.substring(1) : text;
    }

    /** Minimal RFC 4180 parser: quoted fields, escaped quotes, line breaks inside quotes. */
    static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') { field.append('"'); i++; }
                    else quoted = false;
                } else field.append(ch);
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',') {
                row.add(field.toString()); field.setLength(0);
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                row.add(field.toString()); field.setLength(0);
                rows.add(row); row = new ArrayList<>();
            } else field.append(ch);
        }
        if (field.length() > 0 || !row.isEmpty()) { row.add(field.toString()); rows.add(row); }
        return rows;
    }
}