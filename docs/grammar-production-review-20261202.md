# Grammar production inventory review — 2026-12-02

Pinned implementation review: Parser.java blob e3d22ae432f2e98b248e524f1aee6740333cb5b6.
The inventory gate checks names, not complete grammar equivalence. This review
does not certify all spellings, strict/legacy profiles, typing or execution.

| Previously unlisted production family | Parser correspondence / existing test candidates |
| --- | --- |
| generator_decl, generator_marker | generator modifier/declaration handling; GeneratorCanonicalAdmissionTest, GeneratorLanguageTest |
| external_actor_method_decl | parseExternalActorMethod; ExternalActorReceiverAstAdmissionTest |
| module_contract_body, module_contract_member | parseContract, parseInterface(moduleContract); ModuleActorContractRequirementTest, ModuleContractHardeningTest |
| do_channel_stmt | statement/channel operation parsing; ChannelSelectSyntaxTest |
| match_arm_head, type_test_pattern, structural_match_pattern | parseMatch, parsePattern, parseTildeRecordPattern; StructuralTildeMatchParserTest, CanonicalMatchTildeConformanceGuestTest |
| braced_try_tail, keyword_try_tail, catch_header | parseTry, parseTryKeywordBody; KeywordTryStatementTest, SourceTryFinallyTest |
| pipeline_conditional, pipeline_predicate, pipeline_ternary | parsePipeline, parsePipelinePredicate; PipelineConditionalReceiverTest |
| pipeline_match, value_match_stage_arm, braced_value_match_stage_arm, value_match_stage_pattern, value_match_stage_result | parsePipeline, parseValueMatch; PipelineMatchExpressionTest |
| logic_xor, logic_and | parseLogicalXor, parseLogicalAnd; BooleanIntrinsicsTest |
| empty_named_tuple_type | finite Tuple type parsing; TupleV2CurrentMainProofTest |
| shift | parseShift; previously undefined reference in pipeline_predicate, now defined for canonical scalar shift operators |

The removed condition_and production no longer has a definition. The inventory
comparison remains exact set equality. Previously 188 grammar names versus 166
snapshot names; after defining shift, 189 versus 189.

Known limitations: the full legacy bitwise precedence and channel shorthand
grammar still needs a separate specification review; the parser's profile
admission and typing constraints cannot be inferred from the inventory alone.
The tests listed here are relevant existing coverage, not executed receipts.
Namespace labels are source identity, not package ownership; unmanifested
units use normalized file: identities. Existing isolation tests remain intact.
