%% Executable OTP baseline for SupervisorStrategyTest. A trapped shutdown
%% deliberately delays the last child. Probe its liveness from the actual
%% supervisor start callback so the assertion does not depend on sleep times.
-module(supervisor_retirement_tests).
-behaviour(supervisor).
-include_lib("eunit/include/eunit.hrl").
-export([init/1, start_worker/3, bench/0, bench_sustained/0]).

init({Owner, Strategy, Intensity, Delay}) ->
    Specs = [#{id => Id, start => {?MODULE, start_worker, [Owner, Id, Delay]},
               restart => permanent, shutdown => 5000} || Id <- [a, b, c]],
    {ok, {#{strategy => Strategy, intensity => Intensity, period => 60}, Specs}}.

start_worker(Owner, Id, Delay) ->
    Supervisor = self(),
    PreviousTailAlive = case get(previous_tail) of
        undefined -> false;
        Tail -> is_process_alive(Tail)
    end,
    FirstTail = Delay andalso Id =:= c andalso get(previous_tail) =:= undefined,
    Pid = spawn_link(fun() ->
        process_flag(trap_exit, true),
        Supervisor ! {ready, self()},
        counter(Owner, Supervisor, FirstTail, 0)
    end),
    receive {ready, Pid} -> ok end,
    case Id of c -> put(previous_tail, Pid); _ -> ok end,
    Owner ! {started, Id, Pid, PreviousTailAlive},
    {ok, Pid}.

counter(Owner, Supervisor, Delay, Count) ->
    receive
        {'EXIT', Supervisor, shutdown} when Delay ->
            Owner ! {stopping, self()},
            receive release -> exit(shutdown) end;
        {'EXIT', Supervisor, shutdown} -> exit(shutdown);
        0 -> exit(injected);
        1 ->
            Owner ! {self(), Count + 1},
            counter(Owner, Supervisor, Delay, Count + 1)
    end.

started(Id) ->
    receive
        {started, Actual, Pid, Overlap} ->
            ?assertEqual(Id, Actual),
            ?assertNot(Overlap),
            Pid
    after 2000 -> error({missing_start, Id})
    end.

retirement_test_() ->
    [{atom_to_list(Strategy), fun() -> verify(Strategy) end}
        || Strategy <- [one_for_all, rest_for_one]].

verify(Strategy) ->
    {ok, Sup} = supervisor:start_link(?MODULE, {self(), Strategy, 1, true}),
    unlink(Sup),
    try
        A = started(a),
        B = started(b),
        C = started(c),
        exit(B, kill),
        receive {stopping, C} -> C ! release after 2000 -> error(missing_stop) end,
        case Strategy of
            one_for_all -> ?assertNotEqual(A, started(a));
            rest_for_one -> ?assert(is_process_alive(A))
        end,
        ?assertNotEqual(B, started(b)),
        ?assertNotEqual(C, started(c))
    after
        gen_server:stop(Sup, shutdown, 6000)
    end.

request(Pid, Expected) ->
    Pid ! 1,
    receive {Pid, Value} -> ?assertEqual(Expected, Value)
    after 2000 -> error(missing_reply)
    end.

now_ns() -> erlang:monotonic_time(nanosecond).

%% Run on a dedicated local VM. Exclude expected crash reports from timing.
bench() -> bench(50, 500, false).
bench_sustained() -> bench(1000, 3000, true).

bench(Warmup, Count, Sustained) ->
    Previous = maps:get(level, logger:get_primary_config()),
    ok = logger:set_primary_config(level, none),
    try
        {ok, Sup} = supervisor:start_link(?MODULE, {self(), rest_for_one, Warmup + Count, false}),
        unlink(Sup),
        try
            A = started(a),
            B = started(b),
            C = started(c),
            case Sustained of
                false -> ok;
                true ->
                    lists:foreach(fun(I) -> request(C, I) end, lists:seq(1, 20000)),
                    report(steady, lists:map(fun(I) ->
                        Start = now_ns(),
                        request(C, I),
                        now_ns() - Start
                    end, lists:seq(20001, 100000)))
            end,
            {_, _, Samples} = lists:foldl(fun(I, {OldB, OldC, Acc}) ->
                T0 = now_ns(),
                request(A, 2 * I + 1),
                T1 = now_ns(),
                OldB ! 0,
                request(A, 2 * I + 2),
                T2 = now_ns(),
                NewB = started(b),
                ?assertNot(is_process_alive(OldB)),
                ?assertNot(is_process_alive(OldC)),
                NewC = started(c),
                request(NewB, 1),
                request(NewC, 1),
                T3 = now_ns(),
                Times = {T1 - T0, T2 - T1, T3 - T1},
                {NewB, NewC, case I < Warmup of true -> Acc; false -> [Times | Acc] end}
            end, {B, C, []}, lists:seq(0, Warmup + Count - 1)),
            {Healthy, Neighbor, Recovery} = lists:unzip3(Samples),
            report(healthy, Healthy),
            report(neighbor, Neighbor),
            report(recovery, Recovery)
        after
            gen_server:stop(Sup, shutdown, 6000)
        end
    after
        logger:set_primary_config(level, Previous)
    end.

report(Name, Samples) ->
    Sorted = lists:sort(Samples),
    N = length(Sorted),
    P = fun(Q) -> lists:nth((Q * N + 99) div 100, Sorted) end,
    io:format("THEATRE otp ~p n=~p p50_ns=~p p95_ns=~p p99_ns=~p max_ns=~p~n",
              [Name, N, P(50), P(95), P(99), P(100)]).
