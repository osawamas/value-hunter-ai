package jp.valuehunter.privatewatch;

import java.io.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;

/** Private, per-session snapshots. One writer per directory; no network or Android dependency. */
final class UsDailyHistoryStore {
    record Quote(String symbol, String securityId, BigDecimal close) {}
    record Snapshot(LocalDate day, String source, Map<String, Quote> quotes) {}
    private final Path directory;
    private static final int MAX_ROWS = 12000;
    private static final long MAX_BYTES = 4_194_304;
    UsDailyHistoryStore(Path directory) { this.directory = directory; }
    private Path path(LocalDate day) { return directory.resolve(day + ".tsv"); }
    private static boolean token(String s) { return s != null && s.matches("[A-Za-z0-9.$+^=/_:-]{1,128}"); }
    private static void validate(Quote q) throws IOException {
        if(q == null || !token(q.symbol()) || !token(q.securityId()) || q.close()==null
            || q.close().signum()<=0 || q.close().precision()>64 || Math.abs((long)q.close().scale())>64)
            throw new IOException("Invalid quote");
    }
    synchronized Snapshot read(LocalDate day) throws IOException {
        Path file=path(day);
        if(!Files.exists(file)) return null;
        if(Files.size(file)>MAX_BYTES) throw new IOException("Snapshot too large");
        try(var in=Files.newBufferedReader(file)) {
            String header=in.readLine();
            if(header==null) throw new IOException("Missing header");
            var h=header.split("\t",-1);
            if(h.length!=3 || !h[0].equals("VH1") || !h[1].equals(day.toString()) || !token(h[2])) throw new IOException("Invalid header");
            var quotes=new TreeMap<String,Quote>();
            String line;
            while((line=in.readLine())!=null){
                var fields=line.split("\t",-1);
                if(fields.length!=3 || quotes.size()>=MAX_ROWS) throw new IOException("Invalid row count or shape");
                var q=new Quote(fields[0],fields[1],new BigDecimal(fields[2])); validate(q);
                if(quotes.putIfAbsent(q.symbol(),q)!=null) throw new IOException("Duplicate symbol");
            }
            return new Snapshot(day,h[2],Map.copyOf(quotes));
        } catch(IllegalArgumentException bad){throw new IOException("Invalid number",bad);}
    }
    synchronized void merge(LocalDate day,String source,Collection<Quote> incoming) throws IOException {
        if(day==null || !token(source) || incoming==null || incoming.size()>MAX_ROWS) throw new IOException("Invalid snapshot");
        var old=read(day); var merged=new TreeMap<String,Quote>();
        if(old!=null){if(!source.equals(old.source())) throw new IOException("Source mismatch"); merged.putAll(old.quotes());}
        var seen=new HashSet<String>();
        for(var q:incoming){validate(q); if(!seen.add(q.symbol())) throw new IOException("Duplicate input");
            var prior=merged.get(q.symbol());
            if(prior!=null && (!prior.securityId().equals(q.securityId()) || prior.close().compareTo(q.close())!=0))
                throw new IOException("Conflicting quote; explicit reconciliation required");
            merged.putIfAbsent(q.symbol(),q);
        }
        if (old != null && merged.size() == old.quotes().size()) return;
        if(merged.size()>MAX_ROWS) throw new IOException("Too many rows");
        Files.createDirectories(directory); Path temp=Files.createTempFile(directory,"history-",".tmp");
        try {
            try(var stream=new FileOutputStream(temp.toFile()); var out=new BufferedWriter(new OutputStreamWriter(stream,java.nio.charset.StandardCharsets.UTF_8))){
                out.write("VH1\t"+day+"\t"+source+"\n");
                for(var q:merged.values()) out.write(q.symbol()+"\t"+q.securityId()+"\t"+q.close().toPlainString()+"\n");
                out.flush(); stream.getFD().sync();
            }
            if(Files.size(temp)>MAX_BYTES) throw new IOException("Snapshot too large");
            Files.move(temp,path(day),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }
    synchronized int availablePrefix(List<LocalDate> sessions) {
        int found = 0;
        for (int index = sessions.size() - 1; index >= 0 && Files.isRegularFile(path(sessions.get(index))); index--)
            found++;
        return found;
    }

    synchronized String revision(List<LocalDate> sessions) throws IOException {
        var result = new StringBuilder();
        for (var day : sessions) {
            var file = path(day);
            if (Files.isRegularFile(file))
                result.append(day).append(':').append(Files.size(file)).append(':')
                        .append(Files.getLastModifiedTime(file).toMillis()).append(';');
        }
        return result.toString();
    }

    synchronized void prune(LocalDate cutoff) throws IOException {
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.newDirectoryStream(directory, "*.tsv")) {
            for (var file : files) {
                String name = file.getFileName().toString();
                if (name.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}\\.tsv")
                        && name.substring(0, 10).compareTo(cutoff.toString()) < 0)
                    Files.deleteIfExists(file);
            }
        }
    }

    synchronized Map<LocalDate,UsDailyHistory.Bar> bars(List<LocalDate> sessions,String symbol,String securityId,String source) throws IOException {
        var result=new HashMap<LocalDate,UsDailyHistory.Bar>();
        for(var day:sessions){var s=read(day); if(s==null || !source.equals(s.source())) continue;
            var q=s.quotes().get(symbol); if(q!=null && securityId.equals(q.securityId()))
                result.put(day,new UsDailyHistory.Bar(day,q.close(),source));}
        return result;
    }
    /** Read each session once, then assess the longest contiguous usable suffix per issuer.
     * Caller supplies verified exchange sessions and issuer-specific action coverage. */
    record Coverage(LocalDate from, LocalDate through, Set<LocalDate> splits) {}
    record Batch(Map<String,UsDailyHistory.Shock> shocks, int reads, int unavailableDays) {}
    synchronized Batch batch(List<LocalDate> sessions, Map<String,String> identities, String source,
                             Map<String,Coverage> coverage) throws IOException {
        if(sessions==null || sessions.size()<6 || !token(source) || identities==null || coverage==null
                || identities.size()>MAX_ROWS) throw new IOException("Invalid batch");
        LocalDate previous=null;
        for(var day:sessions){if(day==null || previous!=null && !day.isAfter(previous))
            throw new IOException("Unordered sessions"); previous=day;}
        var window=sessions.subList(Math.max(0,sessions.size()-21),sessions.size());
        var snapshots=new ArrayList<Snapshot>(); int unavailable=0;
        for(var day:window){Snapshot snap=null;try{snap=read(day);}catch(IOException bad){/* isolate damaged session */}
            if(snap!=null && !source.equals(snap.source()))snap=null;
            if(snap==null)unavailable++; snapshots.add(snap);}
        var result=new HashMap<String,UsDailyHistory.Shock>();
        for(var entry:identities.entrySet()){
            var symbol=entry.getKey();var id=entry.getValue();var action=coverage.get(symbol);
            if(!token(symbol)||!token(id)||action==null||action.from()==null||action.through()==null||action.splits()==null)continue;
            var bars=new HashMap<LocalDate,UsDailyHistory.Bar>();int start=window.size();
            for(int j=window.size()-1;j>=0;j--){var day=window.get(j);var snap=snapshots.get(j);
                if(snap==null||day.isBefore(action.from())||day.isAfter(action.through())||action.splits().contains(day))break;
                var q=snap.quotes().get(symbol);if(q==null||!id.equals(q.securityId()))break;
                bars.put(day,new UsDailyHistory.Bar(day,q.close(),source));start=j;}
            if(window.size()-start<6)continue;
            var shock=UsDailyHistory.calculate(window.subList(start,window.size()),bars,source,action.through(),action.from(),action.splits());
            if(shock!=null)result.put(symbol,shock);
        }
        return new Batch(Map.copyOf(result),window.size(),unavailable);
    }
}
