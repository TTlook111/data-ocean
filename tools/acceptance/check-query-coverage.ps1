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

# JaCoCo 顶层计数必须存在。没有该类覆盖项的单个包可以省略其计数。
function Read-JavaCoverageCounter {
    param([System.Xml.XmlNode]$Node, [ValidateSet('LINE', 'BRANCH')][string]$Type, [switch]$AllowMissing)
    $counters = $Node.SelectNodes("counter[@type='$Type']")
    if ($AllowMissing -and $counters.Count -eq 0) {
        # JaCoCo 不输出没有可统计行或分支的包级计数，顶层累计仍须完整对账。
        return [pscustomobject]@{ covered = 0; total = 0 }
    }
    if ($counters.Count -ne 1) {
        throw "Java 问数覆盖率报告缺少唯一的 $Type 计数"
    }
    $coveredText = $counters[0].GetAttribute('covered')
    $missedText = $counters[0].GetAttribute('missed')
    [int]$covered = 0
    [int]$missed = 0
    if ($coveredText -notmatch '\A[0-9]+\z' -or $missedText -notmatch '\A[0-9]+\z' -or
        ![int]::TryParse($coveredText, [ref]$covered) -or
        ![int]::TryParse($missedText, [ref]$missed) -or
        ([long]$covered + [long]$missed) -gt [int]::MaxValue) {
        throw "Java 问数覆盖率报告的 $Type 计数无效"
    }
    return [pscustomobject]@{
        covered = $covered
        total = $covered + $missed
    }
}

# 单端提交检查可独立验收，三端联查仍沿用相同的输入核对与结果格式。
if (!$JavaReport -and !$PythonReport -and !$FrontendReport) {
    throw '需要至少一份实际问数覆盖率报告'
}
$results = @(
    if ($JavaReport) {
        # 只接受本次实际报告文件，明确区分报告无效与覆盖率低于门槛。
        if (!(Test-Path -LiteralPath $JavaReport -PathType Leaf)) {
            throw "Java 问数覆盖率报告缺失或不是文件 ($JavaReport)"
        }
        try {
            [xml]$java = Get-Content -LiteralPath $JavaReport -Raw
        } catch {
            throw "Java 问数覆盖率报告无法读取或解析 ($JavaReport)"
        }
        $report = if ($null -ne $java) { $java.SelectSingleNode('/report') }
        if ($null -eq $report) {
            throw 'Java 问数覆盖率报告缺少 report 根节点'
        }
        $packages = $report.SelectNodes('package')
        # 当前 Maven profile 生成单项目报告，防止混入组或嵌套包的覆盖率被累计到问数门槛。
        if (!$packages.Count -or $report.SelectNodes('.//group').Count -gt 0 -or
            $report.SelectNodes('.//package').Count -ne $packages.Count -or
            ($packages | Where-Object { $_.GetAttribute('name') -cnotlike 'com/dataocean/module/query/*' -and $_.GetAttribute('name') -cne 'com/dataocean/module/query' })) {
            throw 'Java 报告必须限定在 com.dataocean.module.query'
        }
        if ($packages | Group-Object -CaseSensitive { $_.GetAttribute('name') } | Where-Object Count -gt 1) {
            throw 'Java 问数覆盖率报告包含重复的包'
        }
        $counters = @{}
        foreach ($type in @('LINE', 'BRANCH')) {
            # 对账包级原始计数和顶层汇总，避免只读到损坏的汇总比例就通过验收。
            $summary = Read-JavaCoverageCounter $report $type
            [long]$packageCovered = 0
            [long]$packageTotal = 0
            foreach ($package in $packages) {
                $counter = Read-JavaCoverageCounter $package $type -AllowMissing
                $packageCovered += $counter.covered
                $packageTotal += $counter.total
            }
            if ($summary.covered -ne $packageCovered -or $summary.total -ne $packageTotal) {
                throw "Java 问数覆盖率报告的 $type 汇总与包计数不一致"
            }
            $counters[$type] = $summary
        }
        Measure-QueryCoverage 'Java' $counters['LINE'].covered $counters['LINE'].total $counters['BRANCH'].covered $counters['BRANCH'].total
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
