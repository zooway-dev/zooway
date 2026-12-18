package org.zooway.common.billing.measurement;

/** Physical input evidence at admission, or the quantity authorized by Control for this request. */
public record InferenceMeasure(Basis basis, long quantity, int inputs, Long maxOutputTokens) {
    public enum Basis { TOKEN_IDS, TEXT_BYTES, MODEL_WINDOWS, SEARCH_UNITS, CHARACTERS, AUDIO_SECONDS, SINGLE_RECORDING, TRANSCRIPT_TOKENS }

    public InferenceMeasure(Basis basis, long quantity, int inputs) { this(basis, quantity, inputs, null); }

    public InferenceMeasure {
        if (basis == null || quantity < 1 || inputs < 1 ||
                (basis == Basis.TRANSCRIPT_TOKENS ? maxOutputTokens == null || maxOutputTokens < 1 : maxOutputTokens != null))
            throw new IllegalArgumentException("Expected a positive inference input measurement");
    }

    public boolean covers(InferenceMeasure actual) {
        if (actual == null || actual.inputs > inputs) return false;
        if (basis == Basis.MODEL_WINDOWS) return actual.basis == Basis.TEXT_BYTES;
        if (basis == Basis.TRANSCRIPT_TOKENS) return actual.basis == Basis.SINGLE_RECORDING || actual.basis == Basis.AUDIO_SECONDS;
        return basis == actual.basis && actual.quantity <= quantity;
    }
}
