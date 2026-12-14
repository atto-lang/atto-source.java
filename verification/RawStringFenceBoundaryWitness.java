package dev.oreslang.parser;

/** Boundary checks for the real raw-fence helper at nonzero source offsets. */
public final class RawStringFenceBoundaryWitness {
    private static void require(boolean ok) { if (!ok) throw new AssertionError("raw fence boundary"); }
    public static void main(String[] args) {
        int cases=0, negatives=0;
        for (char quote : new char[]{'\'', '"', 0x60}) {
            for (int width=1; width<=32; width++) {
                String open="|".repeat(width)+quote, close=quote+"|".repeat(width);
                for (int wrong : new int[]{0,width-1,width+1,64}) {
                    String prefix="prefix é😀\r\n";
                    String payload="\\${x}\r\n"+quote+"|".repeat(wrong)+"a";
                    String source=prefix+open+payload+close+" tail";
                    int start=prefix.length(), offset=RawStringFence.quoteOffset(source,start);
                    require(offset==start+width);
                    var span=RawStringFence.scan(source,start,offset);
                    require(span.payloadStart()==start+open.length());
                    require(source.substring(span.payloadStart(),span.payloadEnd()).equals(payload));
                    require(source.substring(span.end()).equals(" tail"));
                    cases++;
                    try { RawStringFence.scan(prefix+open+payload,start,offset); throw new AssertionError("accepted wrong close"); }
                    catch (IllegalArgumentException expected) { require(expected.getMessage().startsWith("E_UNTERMINATED_RAW_STRING")); negatives++; }
                }
                String longBody=(quote+"|".repeat(width+1)+"a").repeat(4096);
                var span=RawStringFence.scan(open+longBody+close,0,width);
                require(span.payloadEnd()-span.payloadStart()==longBody.length());
                cases++;
            }
        }
        require(cases==480 && negatives==384);
        System.out.println(cases+" complete boundary cases, "+negatives+" wrong-close rejections, widths 1..32");
    }
}
