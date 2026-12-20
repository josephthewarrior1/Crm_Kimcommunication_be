package com.crm.service;

import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.Event;
import com.crm.domain.PositionLevel;
import com.crm.repository.DatabaseRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Read candidates in the current office's database, after the caller has checked access to the event. */
@Service
public class EventContactPicker {
    private final EntityManager em;
    private final DatabaseRepository databases;

    public EventContactPicker(EntityManager em, DatabaseRepository databases) {
        this.databases = databases;
        this.em = em;
    }

    public record Filters(String search, String company, String position, String industry, String city,
                          Long invitedEventId, int page, int size) {}
    public record Invitation(Long id, String name) {}
    public record Candidate(Database database, List<Invitation> invitedEvents) {}
    public record Options(List<String> companies, List<String> positions, List<String> industries,
                          List<String> cities, List<Invitation> invitedEvents) {}
    public record Result(Long eventId, long total, int page, int size, int totalPages,
                         List<Candidate> items, Options filterOptions) {}

    /** Preserve "Select all matches" across pages without downloading complete contact profiles. */
    @Transactional(readOnly = true)
    public List<Long> matchingIds(Event event, List<Event> visibleEvents, Filters filters) {
        if (event.getSyncDestination() != DatabaseDestination.COMPANY
                && event.getSyncDestination() != DatabaseDestination.PARTICIPANT) {
            throw new IllegalArgumentException("Event must have exactly one database destination");
        }
        Long invited = filters.invitedEventId();
        if (invited != null && (invited.equals(event.getId())
                || visibleEvents.stream().noneMatch(e -> invited.equals(e.getId())))) return List.of();
        return new Eligible(event, filters).query("d.id", Long.class, " order by d.id").getResultList();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result find(Event event, List<Event> visibleEvents, Filters filters) {
        var destination = event.getSyncDestination();
        if (destination != DatabaseDestination.COMPANY && destination != DatabaseDestination.PARTICIPANT) {
            throw new IllegalArgumentException("Event must have exactly one database destination");
        }
        var invitations = visibleEvents.stream()
                .filter(e -> !Objects.equals(e.getId(), event.getId()))
                .map(e -> new Invitation(e.getId(), e.getName()))
                .sorted(Comparator.comparing(Invitation::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(Invitation::id)).toList();
        var visibleIds = invitations.stream().map(Invitation::id).collect(Collectors.toSet());
        int size = Math.max(1, Math.min(filters.size(), 50));
        if (filters.invitedEventId() != null && !visibleIds.contains(filters.invitedEventId())) {
            return new Result(event.getId(), 0, 1, size, 0, List.of(),
                    new Options(List.of(), List.of(), List.of(), List.of(), invitations));
        }

        // Every query uses the same eligibility rules. The collection join happens *after* pagination.
        var eligible = new Eligible(event, filters);
        long total = eligible.query("count(d)", Long.class).getSingleResult();
        int pages = (int) ((total + size - 1) / size);
        int page = Math.max(1, Math.min(filters.page(), pages));
        if (total == 0) return new Result(event.getId(), 0, 1, size, 0, List.of(),
                new Options(List.of(), List.of(), List.of(), List.of(), invitations));

        List<Long> ids = eligible.query("d.id", Long.class,
                        " order by lower(coalesce(d.firstName,'')), lower(coalesce(d.lastName,'')), d.id")
                .setFirstResult((page - 1) * size).setMaxResults(size).getResultList();

        var contacts = databases.findSearchDetailsByIdIn(ids).stream()
                .collect(Collectors.toMap(Database::getId, Function.identity(), (a, b) -> a));
        Map<Long, Set<Long>> history = new HashMap<>();
        if (!visibleIds.isEmpty()) {
            for (Object[] row : em.createQuery("""
                    select p.database.id, p.event.id from EventParticipant p
                    where p.database.id in :ids and p.event.id in :visible
                    """, Object[].class).setParameter("ids", ids).setParameter("visible", visibleIds).getResultList()) {
                history.computeIfAbsent((Long) row[0], ignored -> new HashSet<>()).add((Long) row[1]);
            }
        }
        var items = ids.stream().map(id -> new Candidate(contacts.get(id), invitations.stream()
                .filter(e -> history.getOrDefault(id, Set.of()).contains(e.id())).toList())).toList();
        return new Result(event.getId(), total, page, size, pages, items, eligible.options(invitations));
    }

    private class Eligible {
        private final String org;
        private final String industry;
        private static final String CITY = "trim(case when b.id is null then c.city else b.city end)";
        private final StringBuilder from = new StringBuilder("""
                from Database d left join d.company c left join d.branch b
                where d.isActive = true and not exists
                    (select 1 from EventParticipant p where p.event.id = :target and p.database.id = d.id)
                """);
        private final Map<String, Object> params = new HashMap<>();

        Eligible(Event event, Filters f) {
            boolean company = event.getSyncDestination() == DatabaseDestination.COMPANY;
            org = company ? "trim(c.name)" : "trim(d.institutionName)";
            industry = company ? "trim(c.industry)" : "trim(d.organizationIndustry)";
            from.append(company ? " and (d.databaseDestination = :dest or d.databaseDestination is null)"
                    : " and d.databaseDestination = :dest");
            params.put("dest", event.getSyncDestination());
            params.put("target", event.getId());
            if (f.invitedEventId() != null) {
                from.append(" and exists (select 1 from EventParticipant i where i.database.id = d.id and i.event.id = :invited)");
                params.put("invited", f.invitedEventId());
            }
            exact(org, "company", f.company());
            exact(industry, "industry", f.industry());
            exact(CITY, "city", f.city());
            if (f.position() != null && !f.position().isBlank()) {
                PositionLevel level = PositionLevel.fromValue(f.position());
                if (level.getValue().equalsIgnoreCase(f.position().trim())) {
                    from.append(" and d.positionLevel = :position");
                    params.put("position", level);
                } else {
                    from.append(" and 1 = 0");
                }
            }
            if (f.search() != null && !f.search().isBlank()) {
                // Match every word, including literal % and _, without fetching or joining all email rows.
                for (String word : new LinkedHashSet<>(List.of(f.search().trim().toLowerCase(Locale.ROOT).split("\\s+")))) {
                    String param = "term" + params.size();
                    from.append(" and (locate(:").append(param)
                            .append(", lower(concat(coalesce(d.firstName,''),' ',coalesce(d.lastName,''),' ',coalesce(")
                            .append(org).append(",''),' ',coalesce(d.jobTitle,''),' ',coalesce(d.mobilePhone,'')))) > 0")
                            .append(" or d.id in (select m.database.id from DatabaseEmail m where locate(:")
                            .append(param).append(", lower(m.email)) > 0))");
                    params.put(param, word);
                }
            }
        }

        private void exact(String column, String key, String value) {
            if (value == null || value.isBlank()) return;
            from.append(" and lower(").append(column).append(") = :").append(key);
            params.put(key, value.trim().toLowerCase(Locale.ROOT));
        }

        private <R> TypedQuery<R> query(String fields, Class<R> type) {
            return query(fields, type, "");
        }

        private <R> TypedQuery<R> query(String fields, Class<R> type, String order) {
            TypedQuery<R> query = em.createQuery("select " + fields + " " + from + order, type);
            params.forEach(query::setParameter);
            return query;
        }

        private Options options(List<Invitation> invited) {
            var rows = query("distinct " + org + ", d.positionLevel, " + industry + ", " + CITY, Object[].class)
                    .getResultList();
            return new Options(values(rows, 0), values(rows, 1), values(rows, 2), values(rows, 3), invited);
        }

        private List<String> values(List<Object[]> rows, int column) {
            return rows.stream().map(row -> row[column]).filter(Objects::nonNull)
                    .map(v -> v instanceof PositionLevel level ? level.getValue() : v.toString().trim())
                    .filter(v -> !v.isBlank()).distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
        }
    }
}
