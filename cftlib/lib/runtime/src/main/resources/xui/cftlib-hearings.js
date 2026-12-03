'use strict';
// Loaded into ExUI's node process with --require when a build declares hearings services, which are in
// CFTLIB_HEARINGS_SERVICES as [{"jurisdiction": "DIVORCE", "serviceApi": "http://host.docker.internal:4013"}].
//
// ExUI needs three things for a jurisdiction's hearings, and this gives each from ExUI's own config files rather than
// copies of them in cftlib, so a newer ExUI image's defaults are still followed:
//  - the jurisdiction in HEARINGS_JURISDICTIONS, added to the list ExUI's config gives;
//  - services.hearings.<jurisdiction>.serviceApi, through the variable ExUI's custom-environment-variables.json names
//    for it, or NODE_CONFIG for a jurisdiction it names none for. A value the build already set, in that variable or
//    in NODE_CONFIG, wins;
//  - the jurisdiction in hearingJurisdictionConfig, which ExUI's UI configuration gives the browser and which
//    decides whether the Hearings tab shows. ExUI builds it from a list compiled into its server, so this adds to the
//    response.
const fs = require('fs');
const http = require('http');
const path = require('path');

// Where ExUI serves its UI configuration: the browser reads /external/config/ui/ (EXUI-3967), and the older path is
// kept for backwards compatibility. Express matches either with or without a trailing slash, and in any case.
const CONFIGURATION_UI_PATHS = ['/external/config/ui', '/external/configuration-ui'];

function configurationUiPath(url) {
  const pathname = String(url).split('?')[0].replace(/\/+$/, '').toLowerCase();
  return CONFIGURATION_UI_PATHS.includes(pathname) ? pathname : null;
}
const services = JSON.parse(process.env.CFTLIB_HEARINGS_SERVICES || '[]').map((service) => ({
  jurisdiction: String(service.jurisdiction).toUpperCase(),
  serviceApi: service.serviceApi,
}));

function warn(message) {
  console.warn('**** cftlib: ' + message);
}

function readJson(file) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch (e) {
    return undefined;
  }
}

function lookup(object, keys) {
  return keys.reduce((value, key) => (value && typeof value === 'object' ? value[key] : undefined), object);
}

// The value ExUI's config files give, as the config library layers them, before any variable.
function configured(keys) {
  const dir = process.env.NODE_CONFIG_DIR || path.join(process.cwd(), 'config');
  const environment = process.env.NODE_CONFIG_ENV || process.env.NODE_ENV || 'development';
  let value;
  for (const name of ['default', environment, 'local', 'local-' + environment]) {
    const found = lookup(readJson(path.join(dir, name + '.json')), keys);
    if (found !== undefined) {
      value = found;
    }
  }
  return value;
}

function customVariable(keys) {
  const dir = process.env.NODE_CONFIG_DIR || path.join(process.cwd(), 'config');
  const variable = lookup(readJson(path.join(dir, 'custom-environment-variables.json')), keys);
  return typeof variable === 'string' ? variable : variable && variable.__name;
}

function setIn(object, keys, value) {
  const last = keys[keys.length - 1];
  const parent = keys.slice(0, -1).reduce((o, key) => {
    if (!o[key] || typeof o[key] !== 'object') {
      o[key] = {};
    }
    return o[key];
  }, object);
  parent[last] = value;
}

function ignored(setting, value, service) {
  if (value !== service.serviceApi) {
    warn(setting + ' is set to ' + value + ', so ExUI calls that for ' + service.jurisdiction
      + "'s hearings, not the hearings service at " + service.serviceApi + '.');
  }
}

// The config library gives NODE_CONFIG precedence over the variables, so a value the build put there is kept, and
// the jurisdictions are added where ExUI will read them.
function configureEnvironment() {
  let nodeConfig = {};
  let nodeConfigValid = true;
  try {
    nodeConfig = JSON.parse(process.env.NODE_CONFIG || '{}');
  } catch (e) {
    nodeConfigValid = false;
    warn('NODE_CONFIG is not JSON, so the hearings services are added only through variables: ' + e.message);
  }
  const jurisdictionsKeys = ['services', 'hearings', 'hearingsJurisdictions'];
  const jurisdictionsVariable = customVariable(jurisdictionsKeys) || 'HEARINGS_JURISDICTIONS';
  const inNodeConfig = typeof lookup(nodeConfig, jurisdictionsKeys) === 'string';
  const current = (inNodeConfig ? lookup(nodeConfig, jurisdictionsKeys) : process.env[jurisdictionsVariable])
    || configured(jurisdictionsKeys) || '';
  const jurisdictions = current.split(',').map((j) => j.trim()).filter((j) => j);
  let configChanged = false;
  for (const service of services) {
    if (!jurisdictions.includes(service.jurisdiction)) {
      jurisdictions.push(service.jurisdiction);
    }
    const keys = ['services', 'hearings', service.jurisdiction.toLowerCase(), 'serviceApi'];
    const variable = customVariable(keys);
    if (lookup(nodeConfig, keys)) {
      ignored('NODE_CONFIG\'s ' + keys.join('.'), lookup(nodeConfig, keys), service);
    } else if (variable && process.env[variable]) {
      ignored(variable, process.env[variable], service);
    } else if (variable) {
      process.env[variable] = service.serviceApi;
    } else if (nodeConfigValid) {
      setIn(nodeConfig, keys, service.serviceApi);
      configChanged = true;
    } else {
      warn('ExUI has no variable for ' + service.jurisdiction + "'s hearings component, so it can't be given.");
    }
  }
  if (inNodeConfig) {
    setIn(nodeConfig, jurisdictionsKeys, jurisdictions.join(','));
    configChanged = true;
  } else {
    process.env[jurisdictionsVariable] = jurisdictions.join(',');
  }
  if (configChanged) {
    process.env.NODE_CONFIG = JSON.stringify(nodeConfig);
  }
}

// Adds each service's jurisdiction, for any case type, to the jurisdictions ExUI shows the Hearings tab for. ExUI
// shows it when any entry for the case's jurisdiction matches its case type, so a jurisdiction ExUI already lists for
// some case types, as it does CIVIL, gets an entry of its own for the rest.
function addJurisdictions(configuration) {
  const config = configuration && configuration.hearingJurisdictionConfig;
  if (!config || typeof config.hearingJurisdictions !== 'object' || config.hearingJurisdictions === null) {
    return false;
  }
  const byUser = config.hearingJurisdictions;
  if (Object.keys(byUser).length === 0) {
    byUser['.+'] = [];
  }
  for (const variations of Object.values(byUser)) {
    if (!Array.isArray(variations)) {
      continue;
    }
    for (const service of services) {
      if (!variations.some((variation) => variation && variation.jurisdiction === service.jurisdiction
        && Array.isArray(variation.includeCaseTypes) && variation.includeCaseTypes.includes('.+'))) {
        variations.push({ jurisdiction: service.jurisdiction, includeCaseTypes: ['.+'] });
      }
    }
  }
  return true;
}

function chunk(data, encoding) {
  return Buffer.isBuffer(data) ? data : Buffer.from(data, typeof encoding === 'string' ? encoding : 'utf8');
}

// Holds the response back until it ends, to add to it. Asked uncompressed, so it can be read, and unconditionally, so
// a 304 can't leave the browser with a copy it cached without the hearings services. Its headers are held back too:
// middleware such as compression wraps the response after this does, and sends the headers before passing the body
// on, which would send the length of the body before it is added to.
function rewriteConfigurationUi(req, res, where) {
  delete req.headers['accept-encoding'];
  delete req.headers['if-none-match'];
  delete req.headers['if-modified-since'];
  const chunks = [];
  const end = res.end;
  const writeHead = res.writeHead;
  let head = null;
  let ended = false;
  res.writeHead = function (...args) {
    // Once the body is complete, as when end sends the headers itself because nothing has yet.
    if (ended) {
      return writeHead.apply(this, args);
    }
    head = args;
    return this;
  };
  res.write = function (data, encoding, callback) {
    if (data) {
      chunks.push(chunk(data, encoding));
    }
    const done = typeof encoding === 'function' ? encoding : callback;
    if (done) {
      process.nextTick(done);
    }
    return true;
  };
  res.end = function (data, encoding, callback) {
    if (typeof data === 'function') {
      callback = data;
      data = undefined;
    } else if (typeof encoding === 'function') {
      callback = encoding;
      encoding = undefined;
    }
    if (data) {
      chunks.push(chunk(data, encoding));
    }
    let body = Buffer.concat(chunks);
    if (res.statusCode === 200 && body.length > 0) {
      try {
        const configuration = JSON.parse(body.toString('utf8'));
        if (addJurisdictions(configuration)) {
          body = Buffer.from(JSON.stringify(configuration), 'utf8');
        } else {
          warn(where + ' has no hearingJurisdictionConfig.hearingJurisdictions, so the Hearings tab '
            + 'shows only for the jurisdictions ExUI lists.');
        }
      } catch (e) {
        warn('could not add the hearings services to ' + where + ': ' + e.message);
      }
    }
    ended = true;
    if (!res.headersSent) {
      res.setHeader('Content-Length', body.length);
    }
    if (head) {
      // Without any length writeHead was given, which would replace the one just set.
      writeHead.apply(this, head.map((arg) => (arg && typeof arg === 'object' && !Array.isArray(arg)
        ? Object.fromEntries(Object.entries(arg).filter(([name]) => name.toLowerCase() !== 'content-length'))
        : arg)));
    }
    return end.call(this, body, callback);
  };
}

if (services.length > 0) {
  // NODE_OPTIONS reaches the processes ExUI's start script runs too, which inherit what the first set.
  if (!process.env.CFTLIB_HEARINGS_CONFIGURED) {
    configureEnvironment();
    process.env.CFTLIB_HEARINGS_CONFIGURED = 'true';
  }
  const emit = http.Server.prototype.emit;
  http.Server.prototype.emit = function (event, req, res) {
    const where = event === 'request' && req.method === 'GET' ? configurationUiPath(req.url) : null;
    if (where) {
      rewriteConfigurationUi(req, res, where);
    }
    return emit.apply(this, arguments);
  };
}

module.exports = { addJurisdictions, configurationUiPath, configureEnvironment };
