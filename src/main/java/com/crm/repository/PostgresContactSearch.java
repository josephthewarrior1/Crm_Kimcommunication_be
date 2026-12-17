package com.crm.repository;

import com.crm.util.ContactEmailCategory;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.*;

import static com.crm.util.ContactLabels.*;

/**
 * Only page keys, aggregate counts and distinct choices cross the JDBC boundary.
 * Uses Spring's transaction-bound connection, including the shared-office scope.
 */
@Repository
public class PostgresContactSearch {
    private final NamedParameterJdbcTemplate jdbc;
    private final boolean postgres;

    public PostgresContactSearch(JdbcTemplate template) {
        jdbc = new NamedParameterJdbcTemplate(template);
        postgres = Boolean.TRUE.equals(template.execute((ConnectionCallback<Boolean>) connection ->
                "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())));
    }

    public boolean supported() { return postgres; }

    public record Criteria(String search, Long groupId, Long companyId, Long branchId, String position,
                           String industry, String city, String tab, String destination) {}

    public record Page(List<Long> ids, long companies, long participants, long visible, long clean,
                       int total, long dirty, Map<String, Long> industries) {}

    public record Choice(Long id, Long companyId, String label) {}

    // Filters on the default tab don't need the email join or the completeness rules.
    private static final String EMAILS = """
            left join (
                select database_id,
                       bool_or(valid) as has_address,
                       bool_or(valid and (is_corporate or lower(email_type) = 'company')
                           and lower(split_part(address, '@', 2)) not in (:personalDomains)) as corporate,
                       string_agg(email, ' ') as addresses
                from (
                    select database_id, email, email_type, is_corporate, btrim(email, :trimChars) as address,
                           btrim(email, :trimChars) ~ :validEmail as valid
                    from database_emails
                ) e
                group by database_id
            ) mail on mail.database_id = d.id
            """;

    private static final String BASE = """
            with contacts as not materialized (
                select d.id, d.first_name, d.last_name, d.salutation, d.job_title, d.speciality_division,
                       d.mobile_phone, d.normalized_phone, d.source, d.institution_name, d.participant_category,
                       d.organization_group_name, d.organization_brand_name, d.organization_address,
                       d.organization_office_phone, d.organization_industry, d.organization_size_revenue,
                       d.organization_size_employee, d.organization_branch_name, d.organization_postal_code,
                       d.organization_website, c.id as company_id, b.id as branch_id,
                       coalesce(d.database_destination, 'COMPANY') = 'PARTICIPANT' as participant,
                       c.name as company_name, c.brand_name, c.industry, c.website,
                       g.id as group_id, g.name as group_name, b.name as branch_name, b.company_id as branch_company,
                       case when b.id is null then c.city else b.city end as city,
                       case when b.id is null then c.address else b.address end as address,
                       case when b.id is null then c.office_phone else b.office_phone end as office_phone,
                       case
                           when d.position_level is null then null
                           when lower(d.position_level) ~ 'manager|head' then 'Manajerial/Head'
                           when lower(d.position_level) ~ 'director|general manager|gm|c-level' then 'C-level//GM/Director'
                           when lower(d.position_level) ~ 'staff|engineer|admin' then 'Staff'
                           else 'unknown'
                       end as position_label
                       %s
                from databases d
                left join companies c on c.id = d.company_id
                left join groups g on g.id = c.group_id
                left join company_branches b on b.id = d.branch_id
                %s
                where d.is_active is distinct from false
                  and d.database_destination is distinct from 'BOTH'
                  and not exists (select 1 from flagged_identities f
                                  where f.database_id = d.id and f.status = 'confirmed')
            )
            """;

    // Match ContactPhone.isUsable, including lists in which every token must be valid.
    private static final String CLEAN = """
            case when participant then
              (btrim(coalesce(first_name, ''), :trimChars) <> '' or btrim(coalesce(last_name, ''), :trimChars) <> '')
              and (has_address or (mobile_phone is not null and btrim(mobile_phone, :trimChars) <> ''
                and not exists (
                  select 1 from regexp_split_to_table(btrim(mobile_phone, :trimChars), :delimiters) phone
                  where btrim(phone, :trimChars) !~ :validPhone
                     or length(regexp_replace(phone, '[^0-9]', '', 'g')) not between 6 and 15
                     or phone !~ '[1-9]'
                )))
            else corporate and
              '' <> all(array[
                btrim(coalesce(group_name,''), :trimChars), btrim(coalesce(brand_name,''), :trimChars),
                btrim(coalesce(company_name,''), :trimChars), btrim(coalesce(salutation,''), :trimChars),
                btrim(coalesce(first_name,''), :trimChars), btrim(coalesce(last_name,''), :trimChars),
                btrim(coalesce(position_label,''), :trimChars), btrim(coalesce(job_title,''), :trimChars),
                btrim(coalesce(address,''), :trimChars), btrim(coalesce(office_phone,''), :trimChars),
                btrim(coalesce(mobile_phone,''), :trimChars), btrim(coalesce(industry,''), :trimChars),
                btrim(coalesce(city,''), :trimChars), btrim(coalesce(website,''), :trimChars)
              ])
            end
            """;

    private static final String SEARCH = """
            lower(concat_ws(' ', first_name, last_name, job_title, position_label, speciality_division,
                mobile_phone, normalized_phone, addresses, institution_name, participant_category,
                organization_group_name, organization_brand_name, organization_address,
                organization_office_phone, organization_industry, organization_size_revenue,
                organization_size_employee, organization_branch_name, organization_postal_code,
                organization_website, source, company_name, brand_name, group_name, branch_name,
                city, address, office_phone))
            """;

    private static String sortExpression(String sortBy) {
        String field = sortBy == null ? "id" : sortBy.trim();
        if (field.equalsIgnoreCase("id")) return "id";
        String column = switch (field) {
            case "firstName" -> "first_name";
            case "lastName" -> "last_name";
            case "companyName", "institutionName" -> "case when participant then institution_name else company_name end";
            case "groupName", "organizationGroupName" -> "case when participant then organization_group_name else group_name end";
            case "brandName", "organizationBrandName" -> "case when participant then organization_brand_name else brand_name end";
            case "jobTitle" -> "job_title";
            case "position" -> "position_label";
            case "industry", "organizationIndustry" -> "case when participant then organization_industry else industry end";
            case "city" -> "city";
            default -> "cast(id as text)";
        };
        return "lower(coalesce(" + column + ", '')) collate \"C\"";
    }

    public Page page(Criteria criteria, String sortBy, String sortOrder, int size, long offset) {
        Query q = new Query(criteria, true);
        q.params.put("limit", size);
        q.params.put("offset", offset);
        String order = "sort_key " + ("desc".equalsIgnoreCase(sortOrder) ? "desc" : "asc") + ", id";
        String sql = q.base + """
                , scoped as materialized (
                    select id, participant, clean, %s as selected, %s as matched,
                           %s as sort_key, case when participant then organization_industry else industry end as bucket
                    from classified
                ), hits as materialized (
                    select id, clean, sort_key, bucket from scoped where selected and matched
                ), page as (
                    select id, row_number() over (order by %s) as seq from hits
                    order by %s limit :limit offset :offset
                )
                select 'destinations' as kind, null as label, count(*) filter (where not participant) as n,
                       count(*) filter (where participant) as m from scoped
                union all select 'summary', null, count(*), count(*) filter (where clean) from scoped where selected
                union all select 'industry', bucket, count(*), count(*) filter (where not clean) from hits group by bucket
                union all select 'id', null, id, seq from page
                """.formatted(q.destination, q.matches(null), sortExpression(sortBy), order, order);

        return jdbc.query(sql, q.params, rs -> {
            var ids = new TreeMap<Long, Long>();
            var industries = new HashMap<String, Long>();
            long companies = 0, participants = 0, visible = 0, clean = 0, dirty = 0, total = 0;
            while (rs.next()) {
                long n = rs.getLong("n"), m = rs.getLong("m");
                switch (rs.getString("kind")) {
                    case "destinations" -> { companies = n; participants = m; }
                    case "summary" -> { visible = n; clean = m; }
                    case "industry" -> { industries.put(rs.getString("label"), n); total += n; dirty += m; }
                    case "id" -> ids.put(m, n);
                }
            }
            return new Page(List.copyOf(ids.values()), companies, participants, visible, clean,
                    Math.toIntExact(total), dirty, industries);
        });
    }

    public List<Long> exportIds(Criteria criteria, String sortBy, String sortOrder) {
        Query q = new Query(criteria, false);
        String order = sortExpression(sortBy) + ("desc".equalsIgnoreCase(sortOrder) ? " desc" : " asc");
        String sql = q.base + "select id from classified where " + q.destination + " and " + q.matches(null)
                + " order by " + order + ", id";
        return jdbc.queryForList(sql, q.params, Long.class);
    }

    public Map<String, List<Choice>> options(Criteria criteria) {
        Query q = new Query(criteria, false);
        String sql = q.base + """
                , choices as materialized (
                    select id, group_id, group_name, company_id, company_name, branch_id, branch_name,
                           branch_company, city, industry, position_label
                    from classified where %s and %s
                )
                """.formatted(q.destination, q.common) + String.join("\nunion all\n",
                q.facet("groups", "group_id", "null::bigint", "group_name"),
                q.facet("companies", "company_id", "null::bigint", "company_name"),
                q.facet("branches", "branch_id", "branch_company", "branch_name"),
                q.facet("cities", "null::bigint", "null::bigint", "city"),
                q.facet("industries", "null::bigint", "null::bigint", "industry"),
                q.facet("positionLevels", "null::bigint", "null::bigint", "position_label"))
                + " order by first_id";
        return jdbc.query(sql, q.params, rs -> {
            Map<String, List<Choice>> choices = new HashMap<>();
            while (rs.next()) {
                choices.computeIfAbsent(rs.getString(1), key -> new ArrayList<>())
                        .add(new Choice(rs.getObject(2, Long.class), rs.getObject(3, Long.class), rs.getString(4)));
            }
            return choices;
        });
    }

    private static final String TRIM_CHARS = java.util.stream.IntStream.rangeClosed(1, 32)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    private static final String EMAIL_PART = "[^@[:space:],;\u0085\u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000]+";

    private class Query {
        private final Map<String, Object> params = new HashMap<>();
        private final Map<String, String> filters = new LinkedHashMap<>();
        private final String base, common, destination;

        Query(Criteria c, boolean page) {
            String tab = Objects.toString(c.tab, "").trim().toLowerCase(Locale.ROOT);
            boolean classify = page || tab.equals("dirty") || tab.equals("clean");
            boolean search = c.search != null && !c.search.isBlank();
            boolean email = classify || search;
            params.put("personalDomains", ContactEmailCategory.personalDomains());
            params.put("trimChars", TRIM_CHARS);
            params.put("validEmail", "^" + EMAIL_PART + "@" + EMAIL_PART + "[.]" + EMAIL_PART + "$");
            params.put("validPhone", "^[+]?[0-9() .-]+$");
            params.put("delimiters", "[,;/|\r\n]+");
            base = BASE.formatted(email ? ", coalesce(mail.has_address, false) as has_address,"
                    + " coalesce(mail.corporate, false) as corporate, mail.addresses" : "", email ? EMAILS : "")
                    + ", classified as not materialized (select contacts.*, "
                    + (classify ? CLEAN : "true") + " as clean from contacts)\n";
            destination = switch (Objects.toString(c.destination, "").trim().toLowerCase(Locale.ROOT)) {
                case "company" -> "not participant";
                case "participant" -> "participant";
                default -> "true";
            };
            String matchTab = switch (tab) {
                case "clean" -> "clean";
                case "dirty" -> "not clean";
                default -> "true";
            };
            // strpos treats '%' and '_' literally. All terms must match, even across different fields.
            if (search) {
                params.put("terms", Arrays.asList(c.search.trim().toLowerCase(Locale.ROOT).split("\\s+")));
                common = matchTab + " and not exists (select 1 from unnest(array[:terms]) term"
                        + " where strpos(" + SEARCH + ", term) = 0)";
            } else {
                common = matchTab;
            }
            if (c.groupId != null) add("groups", "group_id = :groups", c.groupId);
            if (c.companyId != null) add("companies", "company_id = :companies", c.companyId);
            if (c.branchId != null) add("branches", "branch_id = :branches", c.branchId);
            if (c.position != null && !c.position.isBlank()) {
                add("positionLevels", "lower(position_label) = :positionLevels", c.position.trim().toLowerCase(Locale.ROOT));
            }
            // Reuse the exact normalization of the export, including industry aliases and city prefixes.
            // Read distinct labels only when the corresponding filter is active.
            if (c.industry != null && !c.industry.isBlank()) {
                String key = normalizeIndustry(c.industry);
                List<String> labels = labels("select distinct industry from companies where industry is not null")
                        .stream().filter(value -> !key.isBlank() && normalizeIndustry(value).equals(key)).toList();
                add("industries", labels.isEmpty() ? "false" : "industry in (:industries)", labels);
            }
            if (c.city != null && !c.city.isBlank()) {
                String key = normalizeCity(c.city);
                List<String> labels = new ArrayList<>(labels("select city from companies union select city from company_branches")
                        .stream().filter(value -> normalizeCity(value).equals(key)).map(value -> Objects.toString(value, "")).toList());
                if (key.isEmpty()) labels.add("");
                add("cities", labels.isEmpty() ? "false" : "coalesce(city, '') in (:cities)", labels);
            }
        }

        List<String> labels(String sql) {
            return jdbc.getJdbcOperations().queryForList(sql, String.class);
        }

        void add(String facet, String predicate, Object value) {
            filters.put(facet, predicate);
            params.put(facet, value);
        }

        String matches(String except) {
            var clauses = new StringJoiner(" and ");
            if (except == null) clauses.add(common);
            filters.forEach((name, predicate) -> { if (!name.equals(except)) clauses.add(predicate); });
            return clauses.setEmptyValue("true").toString();
        }

        // Each dropdown ignores its own selection, and respects all of the others.
        String facet(String name, String id, String parent, String label) {
            return "select '" + name + "', " + id + ", " + parent + ", " + label + ", min(id) as first_id"
                    + " from choices where " + (id.startsWith("null") ? label : id) + " is not null and "
                    + matches(name) + " group by 2, 3, 4";
        }
    }
}
