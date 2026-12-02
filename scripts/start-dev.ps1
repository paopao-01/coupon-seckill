param([switch]$Monitoring)

$ErrorActionPreference = 'Stop'

Push-Location (Join-Path $PSScriptRoot '..')
try {
    if (-not (Test-Path -LiteralPath '.env' -PathType Leaf)) {
        Copy-Item -LiteralPath '.env.example' -Destination '.env'
        throw 'Created .env. Fill in MYSQL_PASSWORD, MYSQL_ROOT_PASSWORD, RABBITMQ_PASSWORD and COUPON_ADMIN_TOKEN, then run this script again.'
    }

    $composeFiles = @('-f', 'compose.yaml')
    if ($Monitoring) {
        $composeFiles += @('-f', 'compose.monitoring.yaml')
    }

    # 复用 Compose 的引号、变量展开和优先级规则，避免应用与容器读到不同配置。
    $resolved = docker compose @composeFiles config --environment
    if ($LASTEXITCODE -ne 0) {
        throw 'Docker Compose could not read the local configuration.'
    }
    $local = @{}
    foreach ($line in $resolved) {
        if ($line -match '^([A-Z_][A-Z0-9_]*)=(.*)$') {
            $local[$Matches[1]] = $Matches[2]
        }
    }

    foreach ($key in @('MYSQL_PASSWORD', 'MYSQL_ROOT_PASSWORD', 'RABBITMQ_PASSWORD', 'COUPON_ADMIN_TOKEN')) {
        if ([string]::IsNullOrWhiteSpace($local[$key])) {
            throw "Set $key in .env. For existing containers, use their current credentials."
        }
    }

    $mysqlPort = if ($local.MYSQL_PORT) { $local.MYSQL_PORT } else { '13306' }
    $mysqlDatabase = if ($local.MYSQL_DATABASE) { $local.MYSQL_DATABASE } else { 'coupon_seckill' }
    $mysqlUser = if ($local.MYSQL_USER) { $local.MYSQL_USER } else { 'coupon' }
    $redisPort = if ($local.REDIS_PORT) { $local.REDIS_PORT } else { '16379' }
    $rabbitPort = if ($local.RABBITMQ_PORT) { $local.RABBITMQ_PORT } else { '15673' }
    $rabbitUser = if ($local.RABBITMQ_USER) { $local.RABBITMQ_USER } else { 'coupon' }
    $appPort = if ($local.APP_PORT) { $local.APP_PORT } else { '8080' }
    $appEnvironment = @{
        SERVER_ADDRESS = '127.0.0.1'
        SERVER_PORT = $appPort
        SPRING_DATASOURCE_URL = "jdbc:mysql://127.0.0.1:$mysqlPort/${mysqlDatabase}?connectionTimeZone=UTC&sslMode=DISABLED&allowPublicKeyRetrieval=true"
        SPRING_DATASOURCE_USERNAME = $mysqlUser
        SPRING_DATASOURCE_PASSWORD = $local.MYSQL_PASSWORD
        SPRING_SQL_INIT_MODE = 'always'
        SPRING_DATA_REDIS_HOST = '127.0.0.1'
        SPRING_DATA_REDIS_PORT = $redisPort
        SPRING_DATA_REDIS_CONNECT_TIMEOUT = '2s'
        SPRING_DATA_REDIS_TIMEOUT = '2s'
        SPRING_RABBITMQ_HOST = '127.0.0.1'
        SPRING_RABBITMQ_PORT = $rabbitPort
        SPRING_RABBITMQ_USERNAME = $rabbitUser
        SPRING_RABBITMQ_PASSWORD = $local.RABBITMQ_PASSWORD
        SPRING_RABBITMQ_CONNECTION_TIMEOUT = '3s'
        MANAGEMENT_ENDPOINT_HEALTH_SHOW_COMPONENTS = 'always'
        COUPON_ADMIN_TOKEN = $local.COUPON_ADMIN_TOKEN
    }
    if ($local.APP_JAVA_HOME) {
        $appEnvironment['JAVA_HOME'] = $local.APP_JAVA_HOME
    }
    if ($Monitoring) {
        $appEnvironment['MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE'] = 'health,prometheus'
    }

    Get-Command mvn -ErrorAction Stop | Out-Null
    docker compose @composeFiles up -d --wait
    if ($LASTEXITCODE -ne 0) {
        throw 'Docker Compose did not start healthy middleware.'
    }

    $previous = @{}
    try {
        foreach ($key in $appEnvironment.Keys) {
            $previous[$key] = [Environment]::GetEnvironmentVariable($key, 'Process')
            [Environment]::SetEnvironmentVariable($key, $appEnvironment[$key], 'Process')
        }
        Write-Host "Starting Coupon Seckill at http://127.0.0.1:$appPort"
        mvn -ntp spring-boot:run
        if ($LASTEXITCODE -ne 0) {
            throw 'Maven could not start Coupon Seckill.'
        }
    } finally {
        foreach ($key in $previous.Keys) {
            [Environment]::SetEnvironmentVariable($key, $previous[$key], 'Process')
        }
    }
} finally {
    Pop-Location
}
