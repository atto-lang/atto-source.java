final class BankTransition {
    public static void main(String[] args) {
        if (args.length != 3) throw new IllegalArgumentException();
        System.out.println(AttoDurableCounterV1.transition(Long.parseLong(args[0]),
                Long.parseLong(args[1]), Long.parseLong(args[2])));
    }
}
