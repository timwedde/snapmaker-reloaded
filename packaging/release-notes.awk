/^## / {
    selected = ($2 == version && $3 == "—" && NF == 4 &&
                $4 ~ /^[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]$/)
    if (selected) matches++
    next
}
selected {
    if (/^- [^[:space:]]/) entries++
    notes = notes $0 "\n"
}
END {
    if (matches != 1 || !entries) {
        print "Expected one dated CHANGELOG.md section with bullets for " version > "/dev/stderr"
        exit 1
    }
    gsub(/^\n+|\n+$/, "", notes)
    print notes
}
