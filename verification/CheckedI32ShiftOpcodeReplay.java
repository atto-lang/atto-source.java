package dev.oreslang.compiler;

/** Independent exhaustive byte-shape controls and real JVM shift witnesses. */
public final class CheckedI32ShiftOpcodeReplay {
    private static void require(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        long shapes=0, accepted=0, witnesses=0;
        for (int op=0;op<256;op++) for (int imm=0;imm<256;imm++) {
            for(boolean target:new boolean[]{false,true}) {
                byte[] code={(byte)op,(byte)imm,0x78};
                boolean expected=!target && op==16 && imm>=6 && imm<=30;
                boolean actual=CheckedI32ShiftOpcode.admitted(code,0,2,target);
                require(actual==expected); shapes++; if(actual) accepted++;
            }
        }
        for (int op=0;op<256;op++) for(boolean target:new boolean[]{false,true}) {
            byte[] code={(byte)op,0x78};
            boolean expected=!target && op>=4 && op<=8;
            boolean actual=CheckedI32ShiftOpcode.admitted(code,0,1,target);
            require(actual==expected); shapes++; if(actual) accepted++;
        }
        for(int k=1;k<=30;k++) {
            long factor=1L<<k;
            int lo=(int)(Integer.MIN_VALUE/factor),hi=(int)(Integer.MAX_VALUE/factor);
            for(int x:new int[]{lo,hi,0,-1,1}) if(x>=lo && x<=hi) {
                require((x<<k)==Math.multiplyExact(x,(int)factor)); witnesses++;
            }
        }
        require(!CheckedI32ShiftOpcode.admitted(null,0,1,false));
        require(!CheckedI32ShiftOpcode.admitted(new byte[]{4,0x78},-1,1,false));
        require(!CheckedI32ShiftOpcode.admitted(new byte[]{4,0x78},0,2,false));
        require(!CheckedI32ShiftOpcode.admitted(new byte[]{4,0x78},1,1,false));
        require(!CheckedI32ShiftOpcode.admitted(new byte[]{4,0x79},0,1,false));
        require(!CheckedI32ShiftOpcode.admitted(new byte[]{0x10,6,0,0x78},0,3,false));
        System.out.printf("CHECKED_I32_SHIFT_OPCODE_PASS shapes=%d accepted=%d witnesses=%d controls=6%n",shapes,accepted,witnesses);
    }
}
