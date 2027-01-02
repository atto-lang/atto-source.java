package dev.oreslang.runtime;

import java.util.Map;

/** The code of one ordinary actor, compiled by {@code ActorProgramAotCompiler}. */
public interface CompiledActorCode extends ActorRuntime.ActorCodeExecutor {
    /** {@code customer:String,number:int} for an operator who chooses by one of them, or {@code none}. */
    String arguments();
    /** The types of its start values and of its messages. An actor can only be replaced by one with the same start values. */
    String signature();
    /** The actors it names, with their signatures. The program that runs it must have them. */
    Map<String, String> uses();
}
