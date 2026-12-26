# A copy of a ciStability Configuration as Code file for a local Jenkins (make run CASC=...): the same views,
# lanes, alert rules and flows, without the chat connections and the notify targets, so a local Jenkins
# evaluates the alerts on real data and never posts them to a real channel.
#
# Drops every "connections:" and "notify:" block: the key's line and what is nested under it.
#   awk -f dev/local-casc.awk ci-stability.yml > work/casc/ci-stability.yml

function indent(line) {
    match(line, /^ */)
    return RLENGTH
}

{
    if (skipping) {
        blank = $0 ~ /^[ \t]*(#.*)?$/
        n = indent($0)
        # nested lines, and list items written at the key's own indent ("notify:" / "- connection: ...")
        if (blank || n > level || (n == level && $0 ~ /^ *- /)) {
            next
        }
        skipping = 0
    }
    if ($0 ~ /^ *(- +)?(connections|notify):[ \t]*(#.*)?$/) {
        skipping = 1
        level = indent($0)
        next
    }
    print
}
