package dev.oreslang.compiler.sql;

import dev.oreslang.parser.SqlNamedSchemaUnitV1;
import dev.oreslang.compiler.checkedstrings.CheckedStringBundleV1;
import dev.oreslang.parser.SqlSchemaDeclarationsV1;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CharacterCodingException;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** Standalone restricted-source exporter; not the general attoc build CLI. */
public final class SqlCheckedExportCli {
    private SqlCheckedExportCli() { }
    public static void main(String[] args){System.exit(run(args,System.out,System.err));}
    public static int run(String[] args,PrintStream out,PrintStream err){
        if(args.length==1 && args[0].equals("--help")){
            out.println("Usage: SqlCheckedExportCli --emit-checked-strings <package> <logical-path> <source-file> <fresh-output-directory>");
            out.println("       SqlCheckedExportCli --check-checked-strings <package> <logical-path> <source-file> <bundle-directory>");
            out.println("       SqlCheckedExportCli --emit-source-bound-strings|--check-source-bound-strings <package> <logical-path> <source-file> <bundle-directory>");
            out.println("       SqlCheckedExportCli --emit-synthetic-ddl <sqlite|postgres> <schema-name> <source-file>");return 0;
        }
        if(args.length==4 && args[0].equals("--emit-synthetic-ddl")) return ddl(args,out,err);
        boolean check=args.length==5 && args[0].equals("--check-checked-strings");
        boolean bound=args.length==5 && (args[0].equals("--emit-source-bound-strings") || args[0].equals("--check-source-bound-strings"));
        if(args.length!=5 || (!bound && !check && !args[0].equals("--emit-checked-strings"))){err.println("Invalid arguments; use --help");return 2;}
        try{
            byte[] source;
            try(var in=Files.newInputStream(Path.of(args[3]))){source=in.readNBytes(65537);}
            if(source.length>65536){err.println("Source budget exceeded");return 2;}
            if(bound){
                var census=SqlNamedSchemaUnitV1.checkDeclared(args[1],args[2],source);
                String identity=new SqlSourceCensusV1.Source(args[1],args[2],source).snapshotIdentity();
                if(args[0].equals("--check-source-bound-strings")){
                    if(!CheckedStringBundleV1.matchesSourceBound(Path.of(args[4]),census.entries(),identity)){
                        err.println("Source-bound bundle differs from source");return 1;
                    }
                    out.println("Matched source-bound artifact bytes; no engine verification");return 0;
                }
                CheckedStringBundleV1.publishSourceBound(Path.of(args[4]),census.entries(),identity);
                out.println("Exported "+census.entries().size()+" source-bound checked SQL occurrences");return 0;
            }
            if(check){
                var census=SqlNamedSchemaUnitV1.checkDeclared(args[1],args[2],source);
                if(!CheckedStringBundleV1.matchesDescribed(Path.of(args[4]),census.entries())){
                    err.println("Checked-string bundle differs from source");return 1;
                }
                out.println("Matched "+census.entries().size()+" checked SQL occurrences; artifact bytes only, no engine verification");return 0;
            }
            var checked=SqlNamedSchemaUnitV1.exportDeclared(Path.of(args[4]),args[1],args[2],source);
            out.println("Exported "+checked.size()+" checked SQL occurrences");return 0;
        }catch(IllegalArgumentException | SqlQueryCheckerV1.SqlCheckException e){err.println("Invalid checked SQL source or arguments");return 2;}
        catch(IOException e){err.println("Source read or artifact publication failed");return 1;}
    }
    private static int ddl(String[] args,PrintStream out,PrintStream err){
        try {
            var dialect=switch(args[1]){
                case "sqlite" -> SqlSyntheticDdlV1.Dialect.SQLITE;
                case "postgres" -> SqlSyntheticDdlV1.Dialect.POSTGRES;
                default -> throw new IllegalArgumentException("dialect");
            };
            byte[] bytes;
            try(var in=Files.newInputStream(Path.of(args[3]))){bytes=in.readNBytes(65537);}
            if(bytes.length>65536) throw new IllegalArgumentException("source budget");
            String source=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            var prefix=SqlSchemaDeclarationsV1.parse(source);
            var schema=prefix.schemas().get(args[2]);
            if(schema==null) throw new IllegalArgumentException("schema name");
            // This command describes the declarations only; it does not certify the suffix.
            out.print(SqlSyntheticDdlV1.render(schema,dialect));return 0;
        }catch(IllegalArgumentException | CharacterCodingException e){err.println("Invalid schema source or arguments");return 2;}
        catch(IOException e){err.println("Source read failed");return 1;}
    }
}
