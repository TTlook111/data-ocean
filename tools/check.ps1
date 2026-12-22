[CmdletBinding()]
param(
    [ValidateSet('All', 'Java', 'Python', 'Frontend')]
    [string] $Lane = 'All',
    [string] $BaseRef = 'HEAD',
    [switch] $Install,
    [switch] $FullJavaFormat
)

$ErrorActionPreference = 'Stop'
$repository = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
# 检查报告和 Java 打包使用独立目录，避免覆盖正在运行的开发 JAR。
$inspectionId = (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [guid]::NewGuid().ToString('N').Substring(0, 8)
$inspection = (New-Item -ItemType Directory -Path (Join-Path $repository "output/check/$inspectionId") -Force).FullName
Write-Host "检查产物 $inspection"

# 执行原生工具并保留其退出状态。
function Invoke-Checked {
    param([string] $Program, [string[]] $Arguments)

    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$Program 返回退出码 $LASTEXITCODE"
    }
}

# 取得相对提交基线的当前 Java 文件，已删除的文件不进入格式检查。
function Get-ChangedJavaFiles {
    Push-Location $repository
    try {
        $base = git rev-parse --verify --end-of-options "$BaseRef^{commit}"
        if ($LASTEXITCODE -ne 0) {
            throw "无法核对 Java 检查基线 $BaseRef"
        }
        $tracked = git -c core.quotepath=false diff --name-only --diff-filter=ACMRT -z $base -- backend/src
        if ($LASTEXITCODE -ne 0) {
            throw '无法读取已跟踪 Java 变更'
        }
        $added = git -c core.quotepath=false ls-files --others --exclude-standard -z -- backend/src
        if ($LASTEXITCODE -ne 0) {
            throw '无法读取新增 Java 文件'
        }
        [string]::Concat([string[]](@($tracked) + @($added))) -split [char]0 |
            Where-Object { $_ -like 'backend/src/*.java' } |
            Sort-Object -Unique
    } finally {
        Pop-Location
    }
}

# Java 使用项目 Wrapper，格式门槛按当前改动检验，全量审计可独立执行。
function Test-Java {
    $files = @()
    if (-not $FullJavaFormat) {
        $files = @(Get-ChangedJavaFiles)
    }
    Push-Location (Join-Path $repository 'backend')
    try {
        $program = if ($IsWindows) { '.\mvnw.cmd' } else { 'bash' }
        $wrapper = if ($IsWindows) { @() } else { @('./mvnw') }
        $javaOutput = Join-Path $inspection 'java'
        $options = @($wrapper) + @('-B', '-s', '.mvn/settings.xml', "-Ddataocean.build.directory=$javaOutput")
        if ($FullJavaFormat) {
            Invoke-Checked $program ($options + @('spotless:check'))
        } elseif ($files.Count) {
            # 用完整仓库路径后缀匹配文件，不把其他包的同名类纳入检查。
            $patterns = foreach ($file in $files) {
                '.*' + [regex]::Escape($file.Substring('backend/'.Length)).Replace('/', '[/\\]') + '$'
            }
            $selection = '-DspotlessFiles=' + ($patterns -join ',')
            Invoke-Checked $program ($options + @($selection, 'spotless:check'))
        } else {
            Write-Host "Java 格式检查范围 $BaseRef 下无变更文件"
        }
        # Maven 可能在缺少执行数据时正常结束，构建结果与覆盖率报告必须分别核对。
        $buildFailure = ''
        try {
            Invoke-Checked $program ($options + @('-Pquery-coverage', '-DskipITs', 'verify'))
        } catch {
            # 覆盖率未达标时 Maven 也可能已生成报告，保留构建失败并继续核对实际计数。
            $buildFailure = "$($_.Exception.Message)。"
        }

        $report = Join-Path $javaOutput 'query-coverage/jacoco.xml'
        try {
            & (Join-Path $PSScriptRoot 'acceptance/check-query-coverage.ps1') -JavaReport $report
        } catch {
            throw "${buildFailure}Java 问数覆盖率未测到有效报告。$($_.Exception.Message)"
        }
        if ($LASTEXITCODE -ne 0) {
            throw "${buildFailure}Java 问数覆盖率已测到但未达标，行和分支都须达到 90%。"
        }
        if ($buildFailure) {
            # 报告达标不能覆盖同一次构建的原始失败。
            throw "${buildFailure}Java 问数覆盖率已测到且达标，构建未通过。"
        }
        Write-Host 'Java 构建成功，问数行和分支覆盖率已测到且达标。'
    } finally {
        Pop-Location
    }
}

# 依赖、静态检查、默认测试路径和构建沿用正式 Python 工程配置。
function Test-Python {
    $previousEnvironment = $env:UV_PROJECT_ENVIRONMENT
    $previousTemp = $env:TMPDIR
    # 开发 API 或 Worker 在 Windows 会锁定入口文件，提交检查独立同步已锁依赖。
    $env:UV_PROJECT_ENVIRONMENT = Join-Path $inspection 'python-env'
    # 测试的捕获和临时文件使用本次可写目录。
    $env:TMPDIR = (New-Item -ItemType Directory -Path (Join-Path $inspection 'python-temp') -Force).FullName
    Push-Location (Join-Path $repository 'python-service')
    try {
        if ($Install) {
            Invoke-Checked 'uv' @('sync', '--locked', '--python', '3.13')
        }
        $options = @('run', '--locked', '--python', '3.13')
        Invoke-Checked 'uv' ($options + @('ruff', 'check', 'src/dataocean_ai', 'tests/unit'))
        Invoke-Checked 'uv' ($options + @('ruff', 'format', '--check', 'src/dataocean_ai', 'tests/unit'))
        # 默认测试仅统计正式问数包，用原有行覆盖率门槛核对原始计数。
        $coverage = Join-Path $inspection 'python-query.cov'
        $report = Join-Path $inspection 'python-query.json'
        $cache = Join-Path $inspection 'python-pytest-cache'
        Invoke-Checked 'uv' ($options + @('coverage', 'run', '--branch', '--source=dataocean_ai.query', '--data-file', $coverage, '-m', 'pytest', '-ra', '-o', "cache_dir=$cache"))
        Invoke-Checked 'uv' ($options + @('coverage', 'json', '--data-file', $coverage, '-o', $report))
        & (Join-Path $PSScriptRoot 'acceptance/check-query-coverage.ps1') -PythonReport $report
        if ($LASTEXITCODE -ne 0) {
            throw 'Python 问数行覆盖率未达到既定门槛'
        }
        Invoke-Checked 'uv' @('build')
    } finally {
        Pop-Location
        $env:UV_PROJECT_ENVIRONMENT = $previousEnvironment
        $env:TMPDIR = $previousTemp
    }
}

# npm 脚本保留原有检查和生产构建，CI 按锁文件安装。
function Test-Frontend {
    $npm = if ($IsWindows) { 'npm.cmd' } else { 'npm' }
    Push-Location (Join-Path $repository 'frontend')
    try {
        if ($Install) {
            Invoke-Checked $npm @('ci')
        }
        foreach ($script in 'lint', 'format:check', 'test:run', 'build') {
            Invoke-Checked $npm @('run', $script)
        }
        # 两个业务门槛由所属 npm 脚本维护，报告分别保留，便于定位失败。
        foreach ($suite in 'query', 'feedback') {
            $report = Join-Path $inspection "frontend-$suite"
            Invoke-Checked $npm @('run', "test:$suite-coverage", '--', "--coverage.reportsDirectory=$report")
        }
    } finally {
        Pop-Location
    }
}

# 一端失败后仍完成其他独立检查，最终状态包含所有失败端。
$lanes = if ($Lane -eq 'All') { @('Java', 'Python', 'Frontend') } else { @($Lane) }
$failed = @()
foreach ($current in $lanes) {
    Write-Host "== $current =="
    try {
        & "Test-$current"
    } catch {
        $failed += $current
        Write-Error "$current 检查失败 $($_.Exception.Message)" -ErrorAction Continue
    }
}
if ($failed.Count) {
    Write-Host "未通过的端 $($failed -join ', ')"
    exit 1
}
