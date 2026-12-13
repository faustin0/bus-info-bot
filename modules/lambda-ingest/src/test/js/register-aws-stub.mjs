import * as nodeModule from "node:module";

const awsSqsStub = "export class SQSClient {} export class SendMessageCommand {}";
const stubUrl = "data:text/javascript," + encodeURIComponent(awsSqsStub);

if (typeof nodeModule.registerHooks === "function") {
  nodeModule.registerHooks({
    resolve(specifier, context, nextResolve) {
      if (specifier === "@aws-sdk/client-sqs") {
        return { url: stubUrl, shortCircuit: true };
      }
      return nextResolve(specifier, context);
    },
  });
} else {
  const loaderHook = `
export async function resolve(specifier, context, nextResolve) {
  if (specifier === "@aws-sdk/client-sqs") {
    return { url: ${JSON.stringify(stubUrl)}, shortCircuit: true };
  }
  return nextResolve(specifier, context);
}
`;
  nodeModule.register("data:text/javascript," + encodeURIComponent(loaderHook));
}
