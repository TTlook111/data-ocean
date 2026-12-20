param(
    [string]$JavaReport,
    [string]$PythonReport,
    [string]$FrontendReport
)

$ErrorActionPreference = 'Stop'

# 使用计数做门槛判断，显示百分比的四舍五入不影响验收。
function Measure-QueryCoverage {
    param([string]$Name, [int]$Covered, [int]$Total, [int]$BranchCovered, [int]$BranchTotal)
    if ($Total -le 0 -or $Covered -lt 0 -or $Covered -gt $Total -or
        $BranchTotal -le 0 -or $BranchCovered -lt 0 -or $BranchCovered -gt $BranchTotal) {
        throw "$Name 没有完整行和分支计数"
    }
    return [pscustomobject]@{
        module = $Name
        lines = [math]::Round(100.0 * $Covered / $Total, 2)
        branches = [math]::Round(100.0 * $BranchCovered / $BranchTotal, 2)
        linesCovered = $Covered
        linesTotal = $Total
        branchesCovered = $BranchCovered
        branchesTotal = $BranchTotal
        # Java 问数同时检查分支，其他端仍沿用各自的行覆盖率要求。
        passed = ($Covered * 10 -ge $Total * 9) -and ($Name -ne 'Java' -or $BranchCovered * 10 -ge $BranchTotal * 9)
    }
}

# 单端提交检查可独立验收，三端联查仍沿用相同的输入核对与结果格式。
if (!$JavaReport -and !$PythonReport -and !$FrontendReport) {
    throw '需要至少一份实际问数覆盖率报告'
}
$results = @(
    if ($JavaReport) {
        [xml]$java = Get-Content -LiteralPath $JavaReport -Raw
        $packages = @($java.report.package)
        if (!$packages.Count -or ($packages | Where-Object { $_.name -notlike 'com/dataocean/module/query/*' -and $_.name -ne 'com/dataocean/module/query' })) {
            throw 'Java 报告必须限定在 com.dataocean.module.query'
        }
        $lines = $java.report.counter | Where-Object type -eq 'LINE'
        $branches = $java.report.counter | Where-Object type -eq 'BRANCH'
        Measure-QueryCoverage 'Java' ([int]$lines.covered) ([int]$lines.covered + [int]$lines.missed) ([int]$branches.covered) ([int]$branches.covered + [int]$branches.missed)
    }
    if ($PythonReport) {
        $python = Get-Content -LiteralPath $PythonReport -Raw | ConvertFrom-Json -AsHashtable
        $files = @($python['files'].Keys)
        if (!$files.Count -or ($files | Where-Object { ($_ -replace '\\', '/') -notmatch '(^|/)dataocean_ai/query/' })) {
            throw 'Python 报告必须限定在 dataocean_ai.query'
        }
        $totals = $python['totals']
        Measure-QueryCoverage 'Python' $totals['covered_lines'] $totals['num_statements'] $totals['covered_branches'] $totals['num_branches']
    }
    if ($FrontendReport) {
        $front = Get-Content -LiteralPath $FrontendReport -Raw | ConvertFrom-Json -AsHashtable
        $files = @($front.Keys | Where-Object { $_ -ne 'total' })
        if (!$files.Count -or ($files | Where-Object { ($_ -replace '\\', '/') -notmatch '(^|/)src/modules/query/' })) {
            throw '前端报告必须限定在 src/modules/query'
        }
        $totals = $front['total']
        Measure-QueryCoverage '前端' $totals['lines']['covered'] $totals['lines']['total'] $totals['branches']['covered'] $totals['branches']['total']
    }
)
ConvertTo-Json -InputObject $results -Depth 4
if ($results | Where-Object { !$_.passed }) {
    exit 1
}
exit 0
