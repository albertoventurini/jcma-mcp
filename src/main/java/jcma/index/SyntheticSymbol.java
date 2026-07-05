package jcma.index;

/**
 * The codec for a synthetic node's <b>surfaced marker</b> (plan §Surfacing synthetic-ness). A
 * generated member has no source body — its declaration range points at the inducing field/type — so
 * a tool response must always say so, or an agent that follows {@code find_definition getName} to a
 * field is misled. The {@link Symbol#SYNTHETIC} flag is the plumbing; this is how the marker rides
 * along without widening the persisted {@link Symbol}: the inducing annotation and anchor are encoded
 * as a compact suffix on the signature (which the store already persists and the response layer
 * already reads), and {@link #render} expands it to a human label at display time.
 *
 * <p>Distinct from the {@code ~} phantom marker — a node is never both (phantom = {@code fileId ==
 * -1}; synthetic = a real file + a field/type anchor).
 */
public final class SyntheticSymbol {

    /** Unit-separator sentinel (U+241F, "␟") delimiting the encoded suffix — never appears in a signature. */
    private static final String SEP = "␟";

    private SyntheticSymbol() {}

    /**
     * Encode a synthetic node's signature: the base signature plus a hidden {@code
     * ␟synthetic␟<annotation>␟<anchor>} suffix. {@code anchor} is the human anchor phrase, e.g.
     * {@code field 'name'} or {@code type declaration}.
     */
    public static String encode(String baseSignature, String inducingAnnotation, String anchor) {
        return baseSignature + SEP + "synthetic" + SEP + inducingAnnotation + SEP + anchor;
    }

    /** The decoded parts of an encoded synthetic signature. */
    public record Marker(String base, String inducingAnnotation, String anchor) {}

    /** Decode an encoded signature, or {@code null} if {@code signature} carries no synthetic suffix. */
    public static Marker parse(String signature) {
        if (signature == null) {
            return null;
        }
        int i = signature.indexOf(SEP + "synthetic" + SEP);
        if (i < 0) {
            return null;
        }
        String[] parts = signature.substring(i + 1).split(SEP, -1);
        // parts = [ "synthetic", annotation, anchor ]
        if (parts.length < 3) {
            return null;
        }
        return new Marker(signature.substring(0, i), parts[1], parts[2]);
    }

    /**
     * The display form of {@code signature}: for a synthetic node,
     * {@code <base> — synthetic (@<annotation>; no source body; declared via <anchor>)}; otherwise
     * {@code signature} unchanged. The single expansion point every surface funnels through, so a
     * synthetic node can never be shown without its marker.
     */
    public static String render(String signature) {
        Marker m = parse(signature);
        if (m == null) {
            return signature;
        }
        return m.base() + " — synthetic (@" + m.inducingAnnotation()
                + "; no source body; declared via " + m.anchor() + ")";
    }
}
